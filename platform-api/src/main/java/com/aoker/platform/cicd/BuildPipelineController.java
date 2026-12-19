package com.aoker.platform.cicd;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** Console operations share the platform record API access boundary. */
@RestController
@RequestMapping("/api/platform/builds")
public class BuildPipelineController {
    private final CiCdPoller pipeline;

    public BuildPipelineController(CiCdPoller pipeline) {
        this.pipeline = pipeline;
    }

    @PostMapping("/{buildId}/stages/{stage}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ObjectNode runStage(@PathVariable("buildId") String buildId, @PathVariable("stage") String stage) {
        return pipeline.runStage(buildId, stage);
    }
}
