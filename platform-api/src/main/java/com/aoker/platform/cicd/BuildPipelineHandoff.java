package com.aoker.platform.cicd;

import com.aoker.platform.records.BuildWorkflowPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

/** Accepts the completed push stage reported by clients that did not call /pushed. */
public final class BuildPipelineHandoff {
    private BuildPipelineHandoff() {}

    public static ObjectNode prepare(JsonNode stored) {
        if (!"BUILDING".equals(stored.path("status").asText())
                || stored.hasNonNull("pipelineSubmittedAt") || stored.hasNonNull("ci")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Build has already been submitted or ended");
        }
        boolean pushed = false;
        for (JsonNode step : stored.path("progress")) {
            if ("gitee-push".equals(step.path("id").asText())
                    && "AI".equals(step.path("phase").asText())
                    && "SUCCESS".equals(step.path("status").asText())) pushed = true;
        }
        if (!pushed) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Report a successful code push before starting CI");
        }
        if (stored.path("repositoryUrl").asText().isBlank() || stored.path("branch").asText().isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Repository and branch are required");
        }
        ObjectNode build = ((ObjectNode) stored).deepCopy();
        String commit = build.path("commit").asText();
        if (commit.isBlank()) commit = build.path("checksEvidence").path("commit").asText();
        build.put("commit", commit);
        BuildWorkflowPolicy.verifyReady(build);
        String imageTag = build.path("imageTag").asText();
        if (imageTag.isBlank()) imageTag = commit;
        if (!imageTag.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Invalid image tag");
        }
        build.put("imageTag", imageTag).put("pipelineSubmittedAt", Instant.now().toString());
        PipelineSupport.queueCi(build);
        PipelineSupport.log(build, "pipeline-handoff", "INFO", "中台依据已成功上报的代码推送阶段接管流水线，commit=" + commit);
        return build;
    }

    /** Partial progress updates remain valid; handoff occurs only once all evidence is ready. */
    public static void acceptIfReady(ObjectNode build) {
        if (!BuildWorkflowPolicy.managed(build)) return;
        try {
            ObjectNode submitted = prepare(build);
            build.setAll(submitted);
        } catch (ResponseStatusException incomplete) {
            // The console displays the remaining prerequisites while the Agent finishes reporting.
        }
    }
}
