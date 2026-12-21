package com.aoker.platform.cicd;

import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@Component
public class CiCdPoller {
    private final PlatformRecordMapper records;
    private final JenkinsClient jenkins;
    private final CdParameters cdParameters;
    private final ObjectMapper json;
    private final ApplicationIdentity identity;
    private final GatewayPublisher publisher;
    private final TransactionTemplate transactions;

    public CiCdPoller(PlatformRecordMapper records, JenkinsClient jenkins, CdParameters cdParameters,
                      ObjectMapper json, ApplicationIdentity identity, GatewayPublisher publisher,
                      PlatformTransactionManager transactionManager) {
        this.records = records;
        this.jenkins = jenkins;
        this.cdParameters = cdParameters;
        this.json = json;
        this.identity = identity;
        this.publisher = publisher;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Scheduled(fixedDelayString = "${platform.ci.poll-ms:5000}")
    public void poll() {
        for (PlatformRecord row : records.findAll("builds")) {
            try {
                // API operations, retries and scheduled polling share the current build row lock.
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
        advance(build);
    }

    private void advance(ObjectNode build) {
        switch (build.path("status").asText()) {
            case "CI_PENDING" -> triggerCi(build);
            case "CI_QUEUED", "CI_RUNNING" -> pollCi(build);
            case "CD_QUEUED" -> {
                if ("QUEUED".equals(build.path("cd").path("status").asText())) pollDeploy(build);
                else triggerDeploy(build);
            }
            case "CD_RUNNING" -> pollDeploy(build);
            case "GATEWAY_QUEUED" -> {
                publisher.publish(build);
                save(build);
            }
            default -> { }
        }
    }

    /** Manual and scheduled operations take the same row lock before dispatching work. */
    public ObjectNode runStage(String buildId, String stage) {
        if (!Set.of("CI", "CD", "GATEWAY").contains(stage)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown pipeline stage");
        }
        String expected = pendingStatus(stage);
        ObjectNode prepared = transactions.execute(transaction -> prepareManualStage(buildId, stage));
        if (!expected.equals(prepared.path("status").asText())) return prepared;
        try {
            return transactions.execute(transaction -> {
                ObjectNode build = readLocked(buildId);
                if (build == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Build not found");
                // The scheduler may already have completed this operation after preparation committed.
                if (expected.equals(build.path("status").asText())) advance(build);
                return build;
            });
        } catch (RuntimeException error) {
            // A failed gateway SQL statement rolls back before its failure is persisted.
            return transactions.execute(transaction -> {
                recordFailure(buildId, error);
                return readLocked(buildId);
            });
        }
    }

    private ObjectNode prepareManualStage(String buildId, String stage) {
        ObjectNode build = readLocked(buildId);
        if (build == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Build not found");
        identity.validateBuild(build);
        String status = build.path("status").asText();
        // A click can race with the scheduler or a response can be lost. Never dispatch twice.
        boolean alreadyStarted = switch (stage) {
            case "CI" -> Set.of("CI_QUEUED", "CI_RUNNING").contains(status) || PipelineSupport.verifiedCi(build);
            case "CD" -> "CD_RUNNING".equals(status) || Set.of("QUEUED", "SUCCESS").contains(build.path("cd").path("status").asText());
            default -> "PUBLISHED".equals(status);
        };
        if (alreadyStarted) return build;
        if (stage.equals("CI") && status.equals("BUILDING")) {
            build = BuildPipelineHandoff.prepare(build);
            status = build.path("status").asText();
        }
        String expected = pendingStatus(stage);
        if (Set.of("FAILED", "CI_FAILED", "CD_FAILED", "GATEWAY_FAILED").contains(status)
                && stage.equals(PipelineSupport.retryStage(build))) {
            PipelineSupport.prepareRetry(build);
        } else if (!expected.equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Complete preceding stages before starting " + stage);
        }
        if (stage.equals("CI")) BuildWorkflowPolicy.verifyReady(build);
        if (!stage.equals("CI") && !PipelineSupport.verifiedCi(build)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Deployment requires verified CI");
        }
        if (stage.equals("GATEWAY") && !"SUCCESS".equals(build.path("cd").path("status").asText())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Gateway publication requires healthy CD");
        }
        PipelineSupport.log(build, "manual-trigger", "INFO", "控制台手动触发 " + stage + " 阶段");
        // Persist retry history and operator intent even if external work later rolls back.
        save(build);
        return build;
    }

    private String pendingStatus(String stage) {
        return switch (stage) {
            case "CI" -> "CI_PENDING";
            case "CD" -> "CD_QUEUED";
            default -> "GATEWAY_QUEUED";
        };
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
        if (!buildUrl.isBlank()) {
            String actualType = reportedProjectType(response);
            String expectedType = build.path("component").asText();
            ci.put("actualProjectType", actualType);
            if (!Set.of("backend", "frontend").contains(expectedType) || !expectedType.equals(actualType)) {
                PipelineSupport.fail(build, "CI", "Jenkins 实际构建参数 PROJECT_TYPE="
                        + (actualType.isBlank() ? "缺失" : actualType) + "，与应用类别 " + expectedType + " 不一致");
                save(build);
                return;
            }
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

    private String reportedProjectType(JsonNode response) {
        for (JsonNode action : response.path("actions")) {
            for (JsonNode parameter : action.path("parameters")) {
                if ("PROJECT_TYPE".equals(parameter.path("name").asText())) return parameter.path("value").asText();
            }
        }
        return "";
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
        ObjectNode cd = build.with("cd");
        try {
            cdParameters.snapshot(build);
            Map<String, String> parameters = CdParameters.parameters(build);
            PipelineSupport.log(build, "cd-trigger", "INFO", "Jenkins CD 请求入参 " + parameters);
            JenkinsClient.Result result = jenkins.triggerCd(parameters);
            if (result.location() == null || result.location().isBlank()) throw new IllegalStateException("Jenkins CD queue URL is missing");
            cd.put("status", "QUEUED").put("queueUrl", result.location()).put("responseStatus", result.status());
            if (result.body() != null) cd.put("responseBody", result.body());
            PipelineSupport.step(build, PipelineSupport.deploymentStep(build), "Jenkins CD 部署").put("status", "RUNNING");
            PipelineSupport.log(build, "cd-trigger", "INFO", "Jenkins CD 响应 HTTP " + result.status() + "，Location=" + result.location());
        } catch (Exception error) {
            PipelineSupport.fail(build, "CD", "Jenkins CD 调用失败 " + error.getMessage());
        }
        save(build);
    }

    private void pollDeploy(ObjectNode build) {
        if (!PipelineSupport.verifiedCi(build)) throw new IllegalStateException("Deployment requires verified CI");
        ObjectNode cd = build.with("cd");
        String buildUrl = cd.path("buildUrl").asText();
        String target = buildUrl.isBlank() ? cd.path("queueUrl").asText() : buildUrl;
        if (!"JENKINS".equals(cd.path("provider").asText()) || target.isBlank()) {
            PipelineSupport.fail(build, "CD", "当前 CD 缺少 Jenkins 任务记录，请点击重试 CD 交由 Jenkins 执行");
            save(build);
            return;
        }
        String pollUrl = target + (target.endsWith("/") ? "" : "/") + "api/json";
        PipelineSupport.log(build, "cd-status", "INFO", "Jenkins CD 状态查询 GET " + pollUrl);
        JsonNode response;
        try {
            JenkinsClient.Result result = jenkins.get(pollUrl);
            PipelineSupport.log(build, "cd-status", "INFO", "Jenkins CD 状态查询出参 HTTP " + result.status() + "，Body=" + result.body());
            response = json.readTree(result.body() == null ? "{}" : result.body());
        } catch (Exception error) {
            PipelineSupport.log(build, "cd-status", "ERROR", "Jenkins CD 状态查询失败，继续等待 " + error.getMessage());
            save(build);
            return; // Never resubmit CD because polling failed.
        }
        if (response.path("cancelled").asBoolean()) {
            PipelineSupport.fail(build, "CD", "Jenkins CD 排队任务已取消");
        } else if (buildUrl.isBlank()) {
            String executable = response.path("executable").path("url").asText();
            if (!executable.isBlank()) {
                cd.put("buildUrl", executable).put("buildNumber", response.path("executable").path("number").asInt())
                        .put("status", "RUNNING");
                build.put("status", "CD_RUNNING");
            }
        } else if (!response.path("building").asBoolean(true) && !response.path("result").asText().isBlank()) {
            String outcome = response.path("result").asText();
            cd.put("result", outcome);
            if (!"SUCCESS".equals(outcome)) {
                PipelineSupport.fail(build, "CD", "Jenkins CD 结果 " + outcome + "，任务=" + buildUrl);
            } else if (!matchesCdParameters(build, response)) {
                PipelineSupport.fail(build, "CD", "Jenkins CD 构建参数与本次部署不一致，拒绝发布网关");
            } else {
                cd.put("status", "SUCCESS").put("completedAt", Instant.now().toString());
                JsonNode parameters = cd.path("parameters");
                build.put("namespace", parameters.path("NAMESPACE").asText())
                        .put("containerPort", Integer.parseInt(parameters.path("CONTAINER_PORT").asText()))
                        .put("servicePort", cd.path("servicePort").asInt());
                PipelineSupport.step(build, PipelineSupport.deploymentStep(build), "Jenkins CD 部署")
                        .put("status", "SUCCESS").put("completedAt", Instant.now().toString());
                build.put("status", "GATEWAY_QUEUED");
                PipelineSupport.log(build, "cd-status", "INFO", "Jenkins CD 成功且部署参数核验通过，等待发布网关");
            }
        }
        save(build);
    }

    private boolean matchesCdParameters(JsonNode build, JsonNode response) {
        Map<String, String> actual = new java.util.HashMap<>();
        for (JsonNode action : response.path("actions")) {
            for (JsonNode parameter : action.path("parameters")) {
                actual.put(parameter.path("name").asText(), parameter.path("value").asText());
            }
        }
        return CdParameters.parameters(build).entrySet().stream()
                .allMatch(entry -> entry.getValue().equals(actual.get(entry.getKey())));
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
        else if (Set.of("CD_QUEUED", "CD_RUNNING").contains(status)) stage = "CD";
        else if (Set.of("CI_PENDING", "CI_QUEUED", "CI_RUNNING").contains(status)) stage = "CI";
        else return;
        PipelineSupport.fail(build, stage, error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        save(build);
    }

    private void save(ObjectNode build) {
        records.upsert(new PlatformRecord("builds", build.path("id").asText(), build.toString()));
    }
}
