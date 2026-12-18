package com.aoker.platform.cicd;

import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

/** Console operation, using the same access boundary as the platform record APIs. */
@RestController
@RequestMapping("/api/platform/builds")
public class BuildRetryController {
    private final PlatformRecordMapper records;
    private final ObjectMapper json;
    private final ApplicationIdentity identity;

    public BuildRetryController(PlatformRecordMapper records, ObjectMapper json, ApplicationIdentity identity) {
        this.records = records;
        this.json = json;
        this.identity = identity;
    }

    @PostMapping("/{buildId}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Transactional
    public ObjectNode retry(@PathVariable("buildId") String buildId) throws Exception {
        PlatformRecord row = records.lockOne("builds", buildId);
        if (row == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Build not found");
        ObjectNode build = (ObjectNode) json.readTree(row.payload());
        identity.validateBuild(build);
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
        records.upsert(new PlatformRecord("builds", buildId, build.toString()));
        return build;
    }
}
