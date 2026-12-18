package com.aoker.platform.cicd;

import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@Component
public class CiCdPoller {
    private final PlatformRecordMapper records;
    private final JenkinsClient jenkins;
    private final DeployServerClient deploy;
    private final ObjectMapper json;
    private final ApplicationIdentity identity;
    private final GatewayPublisher publisher;
    private final TransactionTemplate transactions;

    public CiCdPoller(PlatformRecordMapper records, JenkinsClient jenkins, DeployServerClient deploy,
                      ObjectMapper json, ApplicationIdentity identity, GatewayPublisher publisher,
                      PlatformTransactionManager transactionManager) {
        this.records = records;
        this.jenkins = jenkins;
        this.deploy = deploy;
        this.json = json;
        this.identity = identity;
        this.publisher = publisher;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Scheduled(fixedDelayString = "${platform.ci.poll-ms:5000}")
    public void poll() {
        for (PlatformRecord row : records.findAll("builds")) {
            try {
                // API updates, retries and callbacks share this lock and always use current state.
                transactions.executeWithoutResult(transaction -> pollLocked(row.id()));
            } catch (Exception error) {
                // A failed SQL statement aborts PostgreSQL transactions. Record the failure after rollback.
                try {
                    transactions.executeWithoutResult(transaction -> recordFailure(row.id(), error));
                } catch (Exception persistenceError) {
                    System.err.println("Unable to persist pipeline failure for " + row.id() + ": " + persistenceError.getMessage());
                }
            }
        }
    }

    private void pollLocked(String buildId) {
        ObjectNode build = readLocked(buildId);
        if (build == null) return;
        switch (build.path("status").asText()) {
            case "CI_PENDING" -> triggerCi(build);
            case "CI_QUEUED", "CI_RUNNING" -> pollCi(build);
            case "CD_QUEUED" -> triggerDeploy(build);
            case "GATEWAY_QUEUED" -> {
                publisher.publish(build);
                save(build);
            }
            default -> { }
        }
    }

    private void triggerCi(ObjectNode build) {
        identity.validateBuild(build);
        Map<String, String> parameters = PipelineSupport.ciParameters(build);
        PipelineSupport.step(build, "ci-build", "Jenkins CI 构建").put("status", "RUNNING");
        PipelineSupport.log(build, "ci-trigger", "INFO", "Jenkins 请求入参 " + parameters);
        try {
            JenkinsClient.Result result = jenkins.trigger(parameters);
            if (result.location() == null || result.location().isBlank()) throw new IllegalStateException("Jenkins queue URL is missing");
            build.with("ci").put("status", "QUEUED").put("queueUrl", result.location()).put("responseStatus", result.status());
            if (result.body() != null) build.with("ci").put("responseBody", result.body());
            build.put("status", "CI_QUEUED");
            PipelineSupport.log(build, "ci-trigger", "INFO", "Jenkins 响应 HTTP " + result.status() + "，Location=" + result.location());
        } catch (Exception error) {
            PipelineSupport.fail(build, "CI", "Jenkins 调用失败 " + error.getMessage());
        }
        save(build);
    }

    private void pollCi(ObjectNode build) {
        ObjectNode ci = build.with("ci");
        String queueUrl = ci.path("queueUrl").asText();
        String buildUrl = ci.path("buildUrl").asText();
        String target = buildUrl.isBlank() ? queueUrl : buildUrl;
        if (target.isBlank()) throw new IllegalStateException("Jenkins queue/build URL is missing");
        String pollUrl = target + (target.endsWith("/") ? "" : "/") + "api/json";
        PipelineSupport.log(build, "ci-status", "INFO", "Jenkins 状态查询入参 GET " + pollUrl);
        JsonNode response;
        try {
            JenkinsClient.Result result = jenkins.get(pollUrl);
            PipelineSupport.log(build, "ci-status", "INFO", "Jenkins 状态查询出参 HTTP " + result.status() + "，Body=" + result.body());
            response = result.body() == null ? json.nullNode() : json.readTree(result.body());
        } catch (Exception error) {
            // A temporary status-query error must not cause another Jenkins build to be submitted.
            PipelineSupport.log(build, "ci-status", "ERROR", "Jenkins 状态查询失败，继续等待 " + error.getMessage());
            save(build);
            return;
        }
        if (response.path("cancelled").asBoolean()) {
            PipelineSupport.fail(build, "CI", "Jenkins 排队任务已取消");
        } else if (buildUrl.isBlank() && response.has("executable")) {
            ci.put("buildUrl", response.path("executable").path("url").asText());
            ci.put("buildNumber", response.path("executable").path("number").asInt());
            ci.put("status", "RUNNING");
            build.put("status", "CI_RUNNING");
        } else if (response.path("building").asBoolean(true)) {
            if (!buildUrl.isBlank()) {
                ci.put("status", "RUNNING");
                build.put("status", "CI_RUNNING");
            }
        } else if (!response.path("result").asText().isBlank()) {
            String outcome = response.path("result").asText();
            String verified = verifiedCommit(response, build.path("commit").asText());
            if (!"SUCCESS".equals(outcome) || verified.isBlank()) {
                String message = "SUCCESS".equals(outcome) ? "Jenkins 缺少匹配提交的 SCM 构建证据" : "Jenkins CI 结果 " + outcome;
                PipelineSupport.fail(build, "CI", message);
            } else {
                ci.put("verifiedCommit", verified).put("verifiedAt", Instant.now().toString()).put("status", "SUCCESS");
                PipelineSupport.step(build, "ci-build", "Jenkins CI 构建").put("status", "SUCCESS");
                PipelineSupport.queueCd(build);
                PipelineSupport.log(build, "ci-build", "INFO", "CI 及 commit 核验成功，等待中台执行 CD");
            }
        }
        save(build);
    }

    private String verifiedCommit(JsonNode response, String expected) {
        if (!expected.matches("[a-fA-F0-9]{40}|[a-fA-F0-9]{64}")) return "";
        var revisions = new HashSet<String>();
        revisions.add(response.path("lastBuiltRevision").path("SHA1").asText());
        for (JsonNode action : response.path("actions")) {
            revisions.add(action.path("lastBuiltRevision").path("SHA1").asText());
        }
        return revisions.stream().anyMatch(expected::equalsIgnoreCase) ? expected : "";
    }

    private void triggerDeploy(ObjectNode build) {
        identity.validateBuild(build);
        if (!PipelineSupport.verifiedCi(build)) throw new IllegalStateException("Deployment requires verified CI");
        // Old queued records may predate attempt IDs.
        if (build.path("cd").path("attemptId").asText().isBlank()) PipelineSupport.queueCd(build);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("systemId", build.path("systemId").asText());
        payload.put("buildId", build.path("id").asText());
        payload.put("appId", build.path("appId").asText());
        payload.put("releaseName", build.path("appId").asText());
        payload.put("namespace", build.path("namespace").asText("default"));
        payload.put("chart", build.path("helmChart").asText("./deploy/helm"));
        payload.put("imageTag", build.path("ci").path("imageTag").asText(build.path("imageTag").asText()));
        payload.put("attemptId", build.path("cd").path("attemptId").asText());
        payload.put("callbackUrl", System.getenv().getOrDefault("PLATFORM_CALLBACK_BASE_URL", "http://localhost:8080")
                + "/api/cicd/builds/" + build.path("id").asText() + "/events");
        PipelineSupport.step(build, PipelineSupport.deploymentStep(build), "Helm 部署").put("status", "RUNNING");
        PipelineSupport.log(build, "cd-trigger", "INFO", "deploy-server 请求入参 " + payload);
        try {
            DeployServerClient.Result result = deploy.deploy(payload);
            build.put("status", "CD_RUNNING");
            build.with("cd").put("status", "RUNNING").put("responseStatus", result.status()).put("responseBody", result.body());
            PipelineSupport.log(build, "cd-trigger", "INFO", "deploy-server 响应 HTTP " + result.status() + "，Body=" + result.body());
        } catch (Exception error) {
            PipelineSupport.fail(build, "CD", "deploy-server 调用失败 " + error.getMessage());
        }
        save(build);
    }

    private ObjectNode readLocked(String buildId) {
        PlatformRecord row = records.lockOne("builds", buildId);
        if (row == null) return null;
        try {
            return (ObjectNode) json.readTree(row.payload());
        } catch (Exception error) {
            throw new IllegalStateException("Invalid build JSON: " + buildId, error);
        }
    }

    private void recordFailure(String buildId, Exception error) {
        ObjectNode build = readLocked(buildId);
        if (build == null) return;
        String status = build.path("status").asText();
        String stage;
        if (status.equals("GATEWAY_QUEUED")) stage = "GATEWAY";
        else if (status.equals("CD_QUEUED")) stage = "CD";
        else if (Set.of("CI_PENDING", "CI_QUEUED", "CI_RUNNING").contains(status)) stage = "CI";
        else return;
        PipelineSupport.fail(build, stage, error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        save(build);
    }

    private void save(ObjectNode build) {
        records.upsert(new PlatformRecord("builds", build.path("id").asText(), build.toString()));
    }
}
