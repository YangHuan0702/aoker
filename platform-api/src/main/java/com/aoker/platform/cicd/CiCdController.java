package com.aoker.platform.cicd;

import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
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

@RestController
@RequestMapping("/api/cicd/builds")
public class CiCdController {
    private final PlatformRecordMapper records;
    private final JenkinsClient jenkins;
    private final ObjectMapper json;
    private final ApplicationIdentity identity;
    private final String apiToken;

    public CiCdController(PlatformRecordMapper records, JenkinsClient jenkins, ObjectMapper json,
                          ApplicationIdentity identity,
                          @Value("${platform.ci.api-token:${PLATFORM_TOKEN:}}") String apiToken) {
        this.records = records;
        this.jenkins = jenkins;
        this.json = json;
        this.identity = identity;
        this.apiToken = apiToken;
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
        if (build.hasNonNull("pipelineSubmittedAt")) {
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
        build.put("pipelineSubmittedAt", Instant.now().toString());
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
        if (!"BUILDING".equals(build.path("status").asText()) || build.hasNonNull("pipelineSubmittedAt")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Build cannot be triggered in its current status");
        }
        BuildWorkflowPolicy.verifyReady(build);
        build.put("imageTag", request.imageTag()).put("repositoryUrl", request.gitUrl()).put("branch", request.gitBranch())
                .put("pipelineSubmittedAt", Instant.now().toString());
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
