package com.aoker.platform.cicd;

import com.aoker.platform.records.BuildWorkflowPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class PipelineSupport {
    private PipelineSupport() {}

    static ObjectNode step(ObjectNode build, String id, String title) {
        for (JsonNode node : build.withArray("progress")) {
            if (id.equals(node.path("id").asText())) return (ObjectNode) node;
        }
        return build.withArray("progress").addObject().put("id", id).put("title", title)
                .put("phase", "PIPELINE").put("status", "TODO");
    }

    static String deploymentStep(JsonNode build) {
        return "frontend".equals(build.path("component").asText()) ? "frontend-deploy" : "backend-deploy";
    }

    static void log(ObjectNode build, String step, String level, String message) {
        String time = Instant.now().toString();
        build.withArray("logs").addObject().put("time", time).put("level", level)
                .put("stepId", step).put("message", message);
        build.put("updatedAt", time);
    }

    static boolean verifiedCi(JsonNode build) {
        String commit = build.path("commit").asText();
        return commit.matches("[a-fA-F0-9]{40}|[a-fA-F0-9]{64}")
                && "SUCCESS".equals(build.path("ci").path("status").asText())
                && commit.equalsIgnoreCase(build.path("ci").path("verifiedCommit").asText());
    }

    static Map<String, String> ciParameters(JsonNode build) {
        JsonNode ci = build.path("ci");
        return Map.of("GIT_URL", ci.path("gitUrl").asText(build.path("repositoryUrl").asText()),
                "GIT_BRANCH", ci.path("gitBranch").asText(build.path("branch").asText("main")),
                "GIT_COMMIT", build.path("commit").asText(),
                "APP_NAME", ci.path("appName").asText(build.path("appId").asText()),
                "IMAGE_TAG", ci.path("imageTag").asText(build.path("imageTag").asText()),
                "PROJECT_TYPE", projectType(build));
    }

    private static String projectType(JsonNode build) {
        String component = build.path("component").asText();
        if (!Set.of("backend", "frontend").contains(component)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Jenkins PROJECT_TYPE requires application component backend or frontend");
        }
        return component;
    }

    static void queueCi(ObjectNode build) {
        String projectType = projectType(build);
        String appName = build.path("ci").path("appName").asText(build.path("appId").asText());
        build.remove("cd");
        build.putObject("ci").put("status", "PENDING").put("attemptId", UUID.randomUUID().toString())
                .put("gitUrl", build.path("repositoryUrl").asText()).put("gitBranch", build.path("branch").asText("main"))
                .put("appName", appName).put("imageTag", build.path("imageTag").asText())
                .put("commit", build.path("commit").asText()).put("appId", build.path("appId").asText())
                .put("systemId", build.path("systemId").asText()).put("projectType", projectType);
        build.put("status", "CI_PENDING");
        resetStep(build, "ci-build", "Jenkins CI 构建");
        resetStep(build, deploymentStep(build), "Jenkins CD 部署");
        resetStep(build, "gateway-publish", "发布网关路由");
        for (JsonNode node : build.withArray("progress")) {
            if (Set.of("helm-upgrade", "helm-health").contains(node.path("id").asText())) {
                resetStep(build, node.path("id").asText(), node.path("title").asText());
            }
        }
    }

    static void queueCd(ObjectNode build) {
        if (!verifiedCi(build)) throw new ResponseStatusException(HttpStatus.CONFLICT, "Deployment requires verified CI");
        JsonNode previous = build.path("cd");
        ObjectNode cd = build.putObject("cd").put("status", "PENDING").put("attemptId", UUID.randomUUID().toString());
        if ("JENKINS".equals(previous.path("provider").asText()) && previous.path("parameters").isObject()) {
            cd.put("provider", "JENKINS").set("parameters", previous.path("parameters").deepCopy());
            cd.set("servicePort", previous.path("servicePort"));
        }
        build.put("status", "CD_QUEUED");
        for (JsonNode node : build.withArray("progress")) {
            if (Set.of(deploymentStep(build), "helm-upgrade", "helm-health", "gateway-publish").contains(node.path("id").asText())) {
                resetStep(build, node.path("id").asText(), node.path("title").asText());
            }
        }
    }

    private static void resetStep(ObjectNode build, String id, String title) {
        ObjectNode node = step(build, id, title);
        node.put("status", "TODO");
        node.remove(java.util.List.of("startedAt", "completedAt", "updatedAt"));
    }

    static void fail(ObjectNode build, String stage, String message) {
        String stepId = switch (stage) {
            case "CI" -> "ci-build";
            case "CD" -> deploymentStep(build);
            default -> "gateway-publish";
        };
        build.put("status", stage + "_FAILED").put("failedStage", stepId).put("failure", message);
        if (stage.equals("CI")) build.with("ci").put("status", "FAILED");
        if (stage.equals("CD")) build.with("cd").put("status", "FAILED");
        step(build, stepId, stepId).put("status", "FAILED").put("completedAt", Instant.now().toString());
        log(build, stepId, "ERROR", message);
    }

    static String retryStage(JsonNode build) {
        String status = build.path("status").asText();
        if (!Set.of("FAILED", "CI_FAILED", "CD_FAILED", "GATEWAY_FAILED").contains(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only failed pipeline builds can be retried");
        }
        if (verifiedCi(build)) {
            return "SUCCESS".equals(build.path("cd").path("status").asText()) ? "GATEWAY" : "CD";
        }
        if (build.hasNonNull("ci")) return "CI";
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Pre-CI development failures require a new build");
    }

    static void prepareRetry(ObjectNode build) {
        String stage = PipelineSupport.retryStage(build);
        if (stage.equals("CI") && build.hasNonNull("workflowPolicyVersion")) BuildWorkflowPolicy.verifyReady(build);
        ObjectNode previous = build.deepCopy();
        ObjectNode attempt = build.withArray("pipelineAttempts").addObject()
                .put("time", Instant.now().toString()).put("stage", stage)
                .put("status", previous.path("status").asText()).put("failure", previous.path("failure").asText());
        if (previous.has("ci")) attempt.set("ci", previous.get("ci"));
        if (previous.has("cd")) attempt.set("cd", previous.get("cd"));
        if (previous.has("progress")) attempt.set("progress", previous.get("progress"));
        switch (stage) {
            case "CI" -> PipelineSupport.queueCi(build);
            case "CD" -> PipelineSupport.queueCd(build);
            case "GATEWAY" -> {
                build.put("status", "GATEWAY_QUEUED");
                PipelineSupport.step(build, "gateway-publish", "发布网关路由").put("status", "TODO");
            }
            default -> throw new IllegalStateException("Unknown retry stage");
        }
        build.put("retryCount", build.path("retryCount").asInt() + 1);
        build.remove("failure");
        build.remove("failedStage");
        build.remove("completedAt");
        PipelineSupport.log(build, "retry", "INFO", "中台提交重试，从 " + stage + " 阶段继续，第 " + build.path("retryCount").asInt() + " 次");
    }
}
