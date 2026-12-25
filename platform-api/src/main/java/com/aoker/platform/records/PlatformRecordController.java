package com.aoker.platform.records;

import com.aoker.platform.cicd.BuildPipelineHandoff;
import com.aoker.platform.security.PlatformTenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/platform/{resource}")
public class PlatformRecordController {
    private static final Set<String> RESOURCES = Set.of("apps", "builds", "approvals", "users", "skills", "mcps", "quotas", "audit",
            "models", "aiapps", "knowledge", "documents", "tools", "evals", "traces", "prompt_versions", "tool_approvals");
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
        return mapper.findScoped(resource, systemId, appId).stream().map(this::body).map(node -> visible(resource, node)).toList();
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
        return visible(resource, record);
    }

    @PostMapping
    @Transactional
    public JsonNode create(@PathVariable("resource") String resource, @RequestBody JsonNode body) {
        check(resource);
        checkWrite(resource, body);
        String id = body.path("id").asText("");
        if (id.isBlank() || !body.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A JSON object with id is required");
        }
        if (resource.equals("aiapps")) ((ObjectNode) body).put("promptVersion", 1);
        applyTenant(resource, (ObjectNode) body);
        lockApplicationSystem(resource, body);
        if (resource.equals("builds")) applyBuildTenant((ObjectNode) body);
        validate(resource, (ObjectNode) body);
        if (resource.equals("builds")) BuildWorkflowPolicy.initialize((ObjectNode) body);
        if (resource.equals("apps")) BuildWorkflowPolicy.initializeApp(body);
        PlatformRecord record = new PlatformRecord(resource, id, body.toString());
        if (Set.of("apps", "builds", "aiapps", "models", "knowledge", "tools", "evals", "mcps").contains(resource)) {
            if (mapper.insert(record) == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Record already exists");
        } else {
            mapper.upsert(record);
        }
        if (resource.equals("aiapps")) {
            savePromptVersion(body, 1, null);
        }
        return body;
    }

    @PatchMapping("/{id}")
    @Transactional
    public JsonNode patch(@PathVariable("resource") String resource, @PathVariable("id") String id,
                          @RequestBody JsonNode body) {
        check(resource);
        checkWrite(resource, body);
        if (!body.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A JSON object is required");
        JsonNode stored = body(mapper.lockOne(resource, id));
        if (resource.equals("apps")) lockApplicationSystem(resource, stored);
        ObjectNode candidate = ((ObjectNode) stored).deepCopy();
        candidate.setAll((ObjectNode) body);
        applyTenant(resource, candidate);
        if (resource.equals("builds") && PlatformTenantContext.current() != null
                && !PlatformTenantContext.current().equals(stored.path("tenantId").asText("default")))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "构建不存在");
        if (!id.equals(candidate.path("id").asText())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Record id is immutable");
        }
        if (resource.equals("apps") || resource.equals("builds")) identity.checkImmutable(stored, candidate);
        if (resource.equals("builds")) BuildWorkflowPolicy.checkPatch(stored, candidate);
        if (resource.equals("apps")) BuildWorkflowPolicy.checkAppPatch(stored, candidate);
        if (resource.equals("aiapps")) {
            candidate.put("promptVersion", stored.path("promptVersion").asInt(1));
            if (promptChanged(stored, candidate)) {
                int version = stored.path("promptVersion").asInt(1) + 1;
                String restoredFrom = candidate.path("restoredFrom").isTextual() ? candidate.path("restoredFrom").asText() : null;
                candidate.remove("restoredFrom");
                candidate.put("promptVersion", version);
                candidate.put("updatedAt", java.time.Instant.now().toString());
                savePromptVersion(candidate, version, restoredFrom);
            }
        }
        validate(resource, candidate);
        if (resource.equals("builds")) BuildPipelineHandoff.acceptIfReady(candidate);
        if (resource.equals("approvals") && body.has("status")) {
            candidate.put("decidedAt", java.time.Instant.now().toString());
        }
        mapper.upsert(new PlatformRecord(resource, id, candidate.toString()));
        return visible(resource, candidate);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public ResponseEntity<Void> delete(@PathVariable("resource") String resource, @PathVariable("id") String id) {
        check(resource);
        if (!Set.of("knowledge", "documents", "evals", "mcps").contains(resource)) {
            throw new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED, "该资源不支持删除");
        }
        if (mapper.findOne(resource, id) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (resource.equals("knowledge")) {
            for (PlatformRecord document : mapper.findAll("documents")) {
                JsonNode body = body(document);
                if (id.equals(body.path("knowledgeId").asText())) mapper.deleteOne("documents", document.id());
            }
        }
        mapper.deleteOne(resource, id);
        return ResponseEntity.noContent().build();
    }

    private void lockApplicationSystem(String resource, JsonNode app) {
        String systemId = app.path("systemId").asText("");
        if (resource.equals("apps") && !systemId.isBlank()) mapper.lockSystem(systemId);
    }

    private void validate(String resource, ObjectNode body) {
        if (resource.equals("apps")) identity.validateApplication(body);
        if (resource.equals("builds")) identity.validateBuild(body);
    }

    private boolean promptChanged(JsonNode previous, JsonNode candidate) {
        return !java.util.Objects.equals(previous.path("modelId"), candidate.path("modelId"))
                || !java.util.Objects.equals(previous.path("systemPrompt"), candidate.path("systemPrompt"))
                || !java.util.Objects.equals(previous.path("knowledgeIds"), candidate.path("knowledgeIds"))
                || !java.util.Objects.equals(previous.path("toolIds"), candidate.path("toolIds"))
                || !java.util.Objects.equals(previous.path("mcpIds"), candidate.path("mcpIds"));
    }

    private void savePromptVersion(JsonNode app, int version, String restoredFrom) {
        ObjectNode snapshot = json.createObjectNode().put("id", app.path("id").asText() + "-v" + version)
                .put("appId", app.path("id").asText()).put("version", version)
                .put("createdAt", java.time.Instant.now().toString());
        if (app.has("modelId")) snapshot.set("modelId", app.get("modelId").deepCopy());
        if (app.has("systemPrompt")) snapshot.set("systemPrompt", app.get("systemPrompt").deepCopy());
        if (app.has("knowledgeIds")) snapshot.set("knowledgeIds", app.get("knowledgeIds").deepCopy());
        if (app.has("toolIds")) snapshot.set("toolIds", app.get("toolIds").deepCopy());
        if (app.has("mcpIds")) snapshot.set("mcpIds", app.get("mcpIds").deepCopy());
        if (restoredFrom != null) snapshot.put("restoredFrom", restoredFrom);
        if (mapper.insert(new PlatformRecord("prompt_versions", snapshot.path("id").asText(), snapshot.toString())) == 0)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Prompt 版本已存在");
    }

    private JsonNode visible(String resource, JsonNode node) {
        if (resource.equals("aiapps")) ((ObjectNode) node).remove("apiKeyHash");
        if (resource.equals("tool_approvals")) ((ObjectNode) node).remove("inputSchema");
        if (resource.equals("documents")) ((ObjectNode) node).remove("chunks");
        return node;
    }

    private void checkWrite(String resource, JsonNode input) {
        if (Set.of("prompt_versions", "traces", "documents", "tool_approvals").contains(resource))
            throw new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED);
        if (resource.equals("aiapps") && (input.has("apiKeyHash") || input.has("apiKey")
                || input.has("apiKeyIssuedAt") || input.has("apiKeyPrefix")))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请通过专用接口生成密钥");
    }

    private void applyTenant(String resource, ObjectNode body) {
        String tenant = PlatformTenantContext.current();
        if (tenant == null || resource.equals("audit")) return;
        if (body.has("tenantId") && !tenant.equals(body.path("tenantId").asText()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "记录不能写入其他租户");
        body.put("tenantId", tenant);
    }

    private void applyBuildTenant(ObjectNode build) {
        String tenant = PlatformTenantContext.current();
        if (tenant == null) return;
        JsonNode app = body(mapper.findOne("apps", build.path("appId").asText()));
        if (!tenant.equals(app.path("tenantId").asText("default")))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "应用不存在");
        build.put("tenantId", tenant);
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
