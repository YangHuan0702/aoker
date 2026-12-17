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
import java.util.Map;

@Component
public class CiCdPoller {
    private final PlatformRecordMapper records;
    private final JenkinsClient jenkins;
    private final DeployServerClient deploy;
    private final ObjectMapper json;
    private final ApplicationIdentity identity;
    private final TransactionTemplate transactions;

    public CiCdPoller(PlatformRecordMapper records, JenkinsClient jenkins, DeployServerClient deploy,
                      ObjectMapper json, ApplicationIdentity identity, PlatformTransactionManager transactionManager) {
        this.records = records;
        this.jenkins = jenkins;
        this.deploy = deploy;
        this.json = json;
        this.identity = identity;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Scheduled(fixedDelayString = "${platform.ci.poll-ms:10000}")
    public void poll() {
        for (PlatformRecord row : records.findAll("builds")) {
            // Read the current state under the same row lock used by API updates and callbacks.
            transactions.executeWithoutResult(transaction -> pollLocked(row.id()));
        }
    }

    private void pollLocked(String buildId) {
        PlatformRecord row = records.lockOne("builds", buildId);
        if (row == null) return;
        ObjectNode build;
        try {
            build = (ObjectNode) json.readTree(row.payload());
        } catch (Exception error) {
            System.err.println("Invalid build JSON: " + buildId);
            return;
        }
        try {
            String status = build.path("status").asText();
            if ("CI_QUEUED".equals(status) || "CI_RUNNING".equals(status)) {
                pollCi(build);
            } else if ("CD_FAILED".equals(status) && build.path("retryCount").asInt() < 3) {
                build.put("retryCount", build.path("retryCount").asInt() + 1);
                append(build, "retry", "WARN", "CD 失败，自动重试第 " + build.path("retryCount").asInt() + " 次");
                triggerDeploy(build);
            }
        } catch (Exception error) {
            append(build, "ci-status", "ERROR", "CI/CD 状态轮询异常 " + error.getMessage());
            save(build);
        }
    }

    private void pollCi(ObjectNode build) throws Exception {
        ObjectNode ci = build.with("ci");
        String queueUrl = ci.path("queueUrl").asText();
        String buildUrl = ci.path("buildUrl").asText();
        String target = buildUrl.isBlank() ? queueUrl : buildUrl;
        if (target.isBlank()) return;
        String pollUrl = target + (target.endsWith("/") ? "" : "/") + "api/json";
        append(build, "ci-status", "INFO", "Jenkins 状态查询入参 GET " + pollUrl);
        JenkinsClient.Result result = jenkins.get(pollUrl);
        append(build, "ci-status", "INFO", "Jenkins 状态查询出参 HTTP " + result.status() + "，Body=" + result.body());
        JsonNode response = result.body() == null ? json.nullNode() : json.readTree(result.body());
        if (buildUrl.isBlank() && response.has("executable")) {
            ci.put("buildUrl", response.path("executable").path("url").asText());
            ci.put("buildNumber", response.path("executable").path("number").asInt());
            build.put("status", "CI_RUNNING");
            save(build);
            return;
        }
        if (response.path("building").asBoolean(true)) {
            build.put("status", "CI_RUNNING");
            save(build);
            return;
        }
        String outcome = response.path("result").asText();
        if (outcome.isBlank()) {
            save(build);
            return;
        }
        String verified = verifiedCommit(response, build.path("commit").asText());
        if (!"SUCCESS".equals(outcome) || verified.isBlank()) {
            ci.put("status", "FAILED");
            String failure = "SUCCESS".equals(outcome) ? "Jenkins 缺少匹配提交的 SCM 构建证据" : "Jenkins CI 结果 " + outcome;
            build.put("status", "FAILED").put("failure", failure);
            append(build, "ci", "ERROR", failure);
            save(build);
            return;
        }
        ci.put("verifiedCommit", verified).put("verifiedAt", Instant.now().toString()).put("status", "SUCCESS");
        build.put("status", "CD_QUEUED");
        append(build, "ci", "INFO", "CI 构建及 commit 核验成功，开始调用 deploy-server");
        triggerDeploy(build);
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
        if (!"SUCCESS".equals(build.path("ci").path("status").asText())
                || !build.path("commit").asText().equals(build.path("ci").path("verifiedCommit").asText())
                || build.path("commit").asText().isBlank()) {
            build.put("status", "FAILED").put("failure", "部署缺少已核验的 CI commit");
            save(build);
            return;
        }
        build.put("status", "CD_QUEUED");
        save(build);
        Map<String, Object> payload = Map.of(
                "systemId", build.path("systemId").asText(), "buildId", build.path("id").asText(),
                "appId", build.path("appId").asText(), "releaseName", build.path("appId").asText(),
                "namespace", build.path("namespace").asText("default"),
                "chart", build.path("helmChart").asText("./deploy/helm"),
                "imageTag", build.path("ci").path("imageTag").asText(),
                "callbackUrl", System.getenv().getOrDefault("PLATFORM_CALLBACK_BASE_URL", "http://localhost:8080")
                        + "/api/cicd/builds/" + build.path("id").asText() + "/events");
        append(build, "cd-trigger", "INFO", "deploy-server 请求入参 " + payload);
        try {
            DeployServerClient.Result result = deploy.deploy(payload);
            append(build, "cd-trigger", "INFO", "deploy-server 响应出参 HTTP " + result.status() + "，Body=" + result.body());
            build.put("status", "CD_RUNNING");
            build.with("cd").put("status", "RUNNING").put("responseStatus", result.status()).put("responseBody", result.body());
        } catch (Exception error) {
            build.put("status", "FAILED").put("failure", error.getMessage());
            append(build, "cd-trigger", "ERROR", "deploy-server 调用失败 " + error.getMessage());
        }
        save(build);
    }

    private void save(ObjectNode build) {
        records.upsert(new PlatformRecord("builds", build.path("id").asText(), build.toString()));
    }

    private void append(ObjectNode build, String step, String level, String message) {
        build.withArray("logs").addObject().put("time", Instant.now().toString()).put("level", level)
                .put("stepId", step).put("message", message);
        build.put("updatedAt", Instant.now().toString());
    }
}
