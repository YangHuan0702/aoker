package com.aoker.platform.cicd;

import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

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
        PipelineSupport.prepareRetry(build);
        records.upsert(new PlatformRecord("builds", buildId, build.toString()));
        return build;
    }

}
