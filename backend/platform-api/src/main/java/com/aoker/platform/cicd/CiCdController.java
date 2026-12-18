package com.aoker.platform.cicd;

import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/cicd/builds")
public class CiCdController {
    private final PlatformRecordMapper records;
    private final JenkinsClient jenkins;
    private final ObjectMapper json;
    private final ApplicationIdentity identity;
    private final String apiToken;
    private final String callbackToken;

    public CiCdController(PlatformRecordMapper records, JenkinsClient jenkins, ObjectMapper json,
                          ApplicationIdentity identity,
                          @Value("${platform.ci.api-token:${PLATFORM_TOKEN:}}") String apiToken,
                          @Value("${platform.ci.callback-token:${PLATFORM_CALLBACK_TOKEN:}}") String callbackToken) {
        this.records = records;
        this.jenkins = jenkins;
        this.json = json;
        this.identity = identity;
        this.apiToken = apiToken;
        this.callbackToken = callbackToken;
    }

    @PostMapping("/{buildId}/pushed")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Transactional
    public Map<String, Object> pushed(@PathVariable("buildId") String buildId,
                                      @RequestHeader(value = "Authorization", required = false) String auth,
                                      @Valid @RequestBody BuildPushRequest request) {
        check(apiToken, auth);
        ObjectNode build = readBuild(records.lockOne("builds", buildId));
        String commit = request.commit().toLowerCase(java.util.Locale.ROOT);
        String repository = request.repositoryUrl() == null ? build.path("repositoryUrl").asText() : request.repositoryUrl();
        String branch = request.branch() == null ? build.path("branch").asText("main") : request.branch();
        String imageTag = request.imageTag() == null || request.imageTag().isBlank() ? commit : request.imageTag();
        String appName = build.path("component").asText().isBlank()
                ? build.path("appName").asText(build.path("appId").asText()) : build.path("appId").asText();
        validateTrigger(build, new CiTriggerRequest(repository, branch, appName, imageTag, request.systemId(), request.appId()));
        if (repository.isBlank() || branch.isBlank() || !commit.matches("[a-f0-9]{40}|[a-f0-9]{64}")
                || !imageTag.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid repository, branch, commit and image tag are required");
        }
        // A lost HTTP response can be retried without dispatching another pipeline.
        if (build.hasNonNull("executorSubmittedAt")) {
            if (!commit.equalsIgnoreCase(build.path("commit").asText()) || !imageTag.equals(build.path("imageTag").asText())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Push context differs from accepted build");
            }
            return accepted(build);
        }
        if (!"BUILDING".equals(build.path("status").asText())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Build cannot accept a push in its current status");
        }
        build.put("commit", commit).put("branch", branch).put("repositoryUrl", repository).put("imageTag", imageTag);
        PipelineSupport.step(build, "gitee-push", "推送代码到 Gitee").put("phase", "AI")
                .put("status", "SUCCESS").put("completedAt", Instant.now().toString());
        BuildWorkflowPolicy.verifyReady(build);
        build.put("executorSubmittedAt", Instant.now().toString());
        PipelineSupport.log(build, "gitee-push", "INFO", "代码推送完成 " + branch + " @ " + commit
                + (request.message() == null ? "" : "，" + request.message()));
        PipelineSupport.queueCi(build);
        build.with("ci").put("appName", appName);
        save(build);
        return accepted(build);
    }

    /** Compatibility entry point for existing clients. New clients report a completed push. */
    @PostMapping("/{buildId}/ci")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Transactional(noRollbackFor = ResponseStatusException.class)
    public Map<String, Object> trigger(@PathVariable("buildId") String buildId,
                                       @RequestHeader(value = "Authorization", required = false) String auth,
                                       @Valid @RequestBody CiTriggerRequest request) {
        check(apiToken, auth);
        ObjectNode build = readBuild(records.lockOne("builds", buildId));
        validateTrigger(build, request);
        if (!"BUILDING".equals(build.path("status").asText()) || build.hasNonNull("executorSubmittedAt")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Build cannot be triggered in its current status");
        }
        BuildWorkflowPolicy.verifyReady(build);
        build.put("imageTag", request.imageTag()).put("repositoryUrl", request.gitUrl()).put("branch", request.gitBranch())
                .put("executorSubmittedAt", Instant.now().toString());
        PipelineSupport.queueCi(build);
        build.with("ci").put("appName", request.appName());
        Map<String, String> parameters = PipelineSupport.ciParameters(build);
        PipelineSupport.log(build, "ci-trigger", "INFO", "Jenkins 请求入参 " + parameters);
        try {
            JenkinsClient.Result result = jenkins.trigger(parameters);
            if (result.location() == null || result.location().isBlank()) throw new IllegalStateException("Jenkins queue URL is missing");
            ObjectNode ci = build.with("ci");
            ci.put("status", "QUEUED").put("queueUrl", result.location()).put("responseStatus", result.status());
            if (result.body() != null) ci.put("responseBody", result.body());
            build.put("status", "CI_QUEUED");
            PipelineSupport.step(build, "ci-build", "Jenkins CI 构建").put("status", "RUNNING");
            PipelineSupport.log(build, "ci-trigger", "INFO", "Jenkins 响应 HTTP " + result.status() + "，Location=" + result.location());
            save(build);
            return accepted(build);
        } catch (Exception error) {
            PipelineSupport.fail(build, "CI", "Jenkins 调用失败 " + error.getMessage());
            save(build);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Jenkins unavailable", error);
        }
    }

    @PostMapping("/{buildId}/events")
    @Transactional
    public void event(@PathVariable("buildId") String buildId,
                      @RequestHeader(value = "Authorization", required = false) String auth,
                      @RequestBody DeployCallback event) {
        checkCallback(auth);
        ObjectNode build = readBuild(records.lockOne("builds", buildId));
        identity.validateBuild(build);
        for (JsonNode log : build.withArray("logs")) {
            if (event.eventId() != null && event.eventId().equals(log.path("eventId").asText())) return;
        }
        if (BuildWorkflowPolicy.managed(build)) validateDeploymentEvent(build, event);
        ObjectNode log = build.withArray("logs").addObject()
                .put("eventId", event.eventId() == null ? UUID.randomUUID().toString() : event.eventId())
                .put("time", event.timestamp() == null ? Instant.now().toString() : event.timestamp())
                .put("level", event.level() == null ? "INFO" : event.level())
                .put("stepId", event.stepId() == null ? "deploy" : event.stepId()).put("message", event.message());
        if (event.exitCode() != null) log.put("exitCode", event.exitCode());
        if (event.durationMs() != null) log.put("durationMs", event.durationMs());
        if (event.request() != null) log.set("request", event.request());
        if (event.response() != null) log.set("response", json.valueToTree(event.response()));
        if (event.attemptId() != null) log.put("attemptId", event.attemptId());
        boolean failed = Set.of("CD_FAILED", "FAILED").contains(event.status() == null ? "" : event.status());
        if (event.stepId() != null && !event.stepId().isBlank()) {
            String stageStatus = failed ? "FAILED" : event.exitCode() != null && event.exitCode() == 0 ? "SUCCESS" : "RUNNING";
            PipelineSupport.step(build, event.stepId(), event.stepId()).put("phase", "PIPELINE")
                    .put("status", stageStatus).put("updatedAt", Instant.now().toString());
        }
        if (failed) {
            PipelineSupport.fail(build, "CD", event.message() == null ? "Helm deployment failed" : event.message());
        } else if ("PUBLISHED".equals(event.status())) {
            // Persist healthy CD before gateway work so gateway failures can be retried independently.
            build.with("cd").put("status", "SUCCESS").put("completedAt", Instant.now().toString());
            PipelineSupport.step(build, PipelineSupport.deploymentStep(build), "Helm 部署").put("status", "SUCCESS");
            build.put("status", "GATEWAY_QUEUED");
        } else if (event.status() != null) {
            build.put("status", "CD_RUNNING");
            build.with("cd").put("status", "RUNNING");
        }
        build.put("updatedAt", Instant.now().toString());
        save(build);
    }

    private Map<String, Object> accepted(ObjectNode build) {
        return Map.of("buildId", build.path("id").asText(), "systemId", build.path("systemId").asText(),
                "appId", build.path("appId").asText(), "status", build.path("status").asText(),
                "queueUrl", build.path("ci").path("queueUrl").asText());
    }

    private void validateTrigger(ObjectNode build, CiTriggerRequest request) {
        identity.validateBuild(build);
        if ((request.appId() != null && !request.appId().equals(build.path("appId").asText()))
                || (request.systemId() != null && !request.systemId().equals(build.path("systemId").asText()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CI application context differs from build");
        }
        String repository = build.path("repositoryUrl").asText();
        if (!repository.isBlank() && !ApplicationIdentity.sameRepository(repository, request.gitUrl())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CI repository differs from build");
        }
        String branch = build.path("branch").asText();
        if (!branch.isBlank() && !branch.equals(request.gitBranch())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CI branch differs from build");
        }
        if (build.hasNonNull("component") && !build.path("appId").asText().equals(request.appName())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Component image name must equal appId");
        }
    }

    @PostMapping("/{buildId}/status")
    @Transactional
    public Map<String, Object> status(@PathVariable("buildId") String buildId,
                                       @RequestHeader(value = "Authorization", required = false) String auth,
                                       @RequestBody Map<String, Object> body) {
        checkCallback(auth);
        ObjectNode stored = readBuild(records.lockOne("builds", buildId));
        ObjectNode build = stored.deepCopy();
        body.forEach((key, value) -> build.set(key, json.valueToTree(value)));
        identity.checkImmutable(stored, build);
        identity.validateBuild(build);
        if (BuildWorkflowPolicy.managed(stored)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Managed pipeline status must use deployment events");
        }
        build.put("updatedAt", Instant.now().toString());
        save(build);
        return Map.of("buildId", buildId, "status", build.path("status").asText());
    }

    private void validateDeploymentEvent(ObjectNode build, DeployCallback event) {
        if (!PipelineSupport.verifiedCi(build)
                || !Set.of("CD_QUEUED", "CD_RUNNING", "RUNNING").contains(build.path("status").asText())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Deployment requires verified CI and an active deployment");
        }
        String attempt = build.path("cd").path("attemptId").asText();
        if (!attempt.isBlank() && !attempt.equals(event.attemptId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Stale deployment attempt");
        }
        if (event.status() != null && !Set.of("RUNNING", "CD_RUNNING", "FAILED", "CD_FAILED", "PUBLISHED").contains(event.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported deployment status");
        }
        if ("PUBLISHED".equals(event.status()) && (!"helm-health".equals(event.stepId()) || event.exitCode() == null || event.exitCode() != 0)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Publication requires a successful deployment health check");
        }
    }

    private void checkCallback(String auth) {
        if (callbackToken != null && callbackToken.equals(apiToken)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Configure a distinct PLATFORM_CALLBACK_TOKEN");
        }
        check(callbackToken, auth);
    }

    private ObjectNode readBuild(PlatformRecord row) {
        if (row == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Build not found");
        try {
            return (ObjectNode) json.readTree(row.payload());
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private void save(ObjectNode build) {
        records.upsert(new PlatformRecord("builds", build.path("id").asText(), build.toString()));
    }

    static void check(String token, String auth) {
        if (token == null || token.isBlank() || !("Bearer " + token).equals(auth)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid token");
        }
    }
}
