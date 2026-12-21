package com.aoker.platform.records;

import com.aoker.platform.cicd.BuildPipelineHandoff;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/platform/{resource}")
public class PlatformRecordController {
    private static final Set<String> RESOURCES = Set.of("apps", "builds", "approvals", "users", "skills", "mcps", "quotas", "audit");
    private final PlatformRecordMapper mapper;
    private final ObjectMapper json;
    private final ApplicationIdentity identity;

    public PlatformRecordController(PlatformRecordMapper mapper, ObjectMapper json, ApplicationIdentity identity) {
        this.mapper = mapper;
        this.json = json;
        this.identity = identity;
    }

    @GetMapping
    public List<JsonNode> list(@PathVariable("resource") String resource,
                               @RequestParam(value = "systemId", required = false) String systemId,
                               @RequestParam(value = "appId", required = false) String appId) {
        check(resource);
        return mapper.findScoped(resource, systemId, appId).stream().map(this::body).toList();
    }

    @GetMapping("/{id}")
    public JsonNode get(@PathVariable("resource") String resource, @PathVariable("id") String id,
                        @RequestParam(value = "systemId", required = false) String systemId,
                        @RequestParam(value = "appId", required = false) String appId) {
        check(resource);
        JsonNode record = body(mapper.findOne(resource, id));
        String recordAppId = record.path(resource.equals("apps") ? "id" : "appId").asText("");
        if ((systemId != null && !systemId.equals(record.path("systemId").asText("")))
                || (appId != null && !appId.equals(recordAppId))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return record;
    }

    @PostMapping
    @Transactional
    public JsonNode create(@PathVariable("resource") String resource, @RequestBody JsonNode body) {
        check(resource);
        String id = body.path("id").asText("");
        if (id.isBlank() || !body.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A JSON object with id is required");
        }
        lockApplicationSystem(resource, body);
        validate(resource, (ObjectNode) body);
        if (resource.equals("builds")) BuildWorkflowPolicy.initialize((ObjectNode) body);
        if (resource.equals("apps")) BuildWorkflowPolicy.initializeApp(body);
        PlatformRecord record = new PlatformRecord(resource, id, body.toString());
        if (resource.equals("apps") || resource.equals("builds")) {
            if (mapper.insert(record) == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Record already exists");
        } else {
            mapper.upsert(record);
        }
        return body;
    }

    @PatchMapping("/{id}")
    @Transactional
    public JsonNode patch(@PathVariable("resource") String resource, @PathVariable("id") String id,
                          @RequestBody JsonNode body) {
        check(resource);
        if (!body.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A JSON object is required");
        if (resource.equals("apps")) lockApplicationSystem(resource, body(mapper.findOne(resource, id)));
        JsonNode stored = body(mapper.lockOne(resource, id));
        ObjectNode candidate = ((ObjectNode) stored).deepCopy();
        candidate.setAll((ObjectNode) body);
        if (!id.equals(candidate.path("id").asText())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Record id is immutable");
        }
        if (resource.equals("apps") || resource.equals("builds")) identity.checkImmutable(stored, candidate);
        if (resource.equals("builds")) BuildWorkflowPolicy.checkPatch(stored, candidate);
        if (resource.equals("apps")) BuildWorkflowPolicy.checkAppPatch(stored, candidate);
        validate(resource, candidate);
        if (resource.equals("builds")) BuildPipelineHandoff.acceptIfReady(candidate);
        if (resource.equals("approvals") && body.has("status")) {
            candidate.put("decidedAt", java.time.Instant.now().toString());
        }
        mapper.upsert(new PlatformRecord(resource, id, candidate.toString()));
        return candidate;
    }

    private void lockApplicationSystem(String resource, JsonNode app) {
        String systemId = app.path("systemId").asText("");
        if (resource.equals("apps") && !systemId.isBlank()) mapper.lockSystem(systemId);
    }

    private void validate(String resource, ObjectNode body) {
        if (resource.equals("apps")) identity.validateApplication(body);
        if (resource.equals("builds")) identity.validateBuild(body);
    }

    private void check(String resource) {
        if (!RESOURCES.contains(resource)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown platform resource");
    }

    private JsonNode body(PlatformRecord record) {
        if (record == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        try {
            return json.readTree(record.payload());
        } catch (Exception e) {
            throw new IllegalStateException("Invalid stored JSON", e);
        }
    }
}
