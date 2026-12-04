package com.aoker.platform.records;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/platform/{resource}")
public class PlatformRecordController {
    private static final Set<String> RESOURCES = Set.of("apps", "builds", "approvals", "users", "skills", "mcps", "quotas", "audit");
    private final PlatformRecordMapper mapper;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    public PlatformRecordController(PlatformRecordMapper mapper, com.fasterxml.jackson.databind.ObjectMapper json) { this.mapper = mapper; this.json = json; }

    @GetMapping public List<JsonNode> list(@PathVariable("resource") String resource) {
        check(resource); return mapper.findAll(resource).stream().map(this::body).toList();
    }
    @PostMapping public JsonNode create(@PathVariable("resource") String resource, @RequestBody JsonNode body) {
        check(resource); String id = body.path("id").asText("");
        if (id.isBlank() || !body.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A JSON object with id is required");
        mapper.upsert(new PlatformRecord(resource, id, body.toString())); return body;
    }
    @PatchMapping("/{id}") public JsonNode patch(@PathVariable("resource") String resource, @PathVariable("id") String id, @RequestBody JsonNode body) {
        check(resource); if (!body.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A JSON object is required");
        ObjectNode patch = (ObjectNode) body;
        if (resource.equals("approvals") && patch.has("status")) patch.put("decidedAt", java.time.Instant.now().toString());
        if (mapper.patch(resource, id, patch.toString()) == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return body(mapper.findOne(resource, id));
    }
    private void check(String resource) { if (!RESOURCES.contains(resource)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown platform resource"); }
    private JsonNode body(PlatformRecord record) { try { return json.readTree(record.payload()); } catch (Exception e) { throw new IllegalStateException("Invalid stored JSON", e); } }
}
