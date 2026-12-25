package com.aoker.platform.ai;

import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.server.ResponseStatusException;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import com.aoker.platform.security.PlatformTenantContext;

@RestController
public class AiApplicationAccessController {
    private final PlatformRecordMapper records;
    private final ObjectMapper json;
    private final AiRuntimeController runtime;
    private final SecureRandom random = new SecureRandom();

    public AiApplicationAccessController(PlatformRecordMapper records, ObjectMapper json, AiRuntimeController runtime) {
        this.records = records;
        this.json = json;
        this.runtime = runtime;
    }

    @PostMapping("/api/platform/aiapps/{appId}/api-key")
    @Transactional
    public IssuedKey rotateKey(@PathVariable("appId") String appId) {
        PlatformRecord stored = records.lockOne("aiapps", appId);
        if (stored == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "AI 应用不存在");
        String key = "aoker_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random.generateSeed(32));
        try {
            ObjectNode app = (ObjectNode) json.readTree(stored.payload());
            app.put("apiKeyHash", digest(key)).put("apiKeyPrefix", key.substring(0, 14))
                    .put("apiKeyIssuedAt", java.time.Instant.now().toString());
            String tenant = PlatformTenantContext.current();
            if (tenant != null && !tenant.equals(app.path("tenantId").asText("default")))
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "AI 应用不存在");
            records.upsert(new PlatformRecord("aiapps", appId, app.toString()));
            return new IssuedKey(key, app.path("apiKeyPrefix").asText(), app.path("apiKeyIssuedAt").asText());
        } catch (Exception e) {
            if (e instanceof ResponseStatusException status) throw status;
            throw new IllegalStateException("Could not rotate AI application key", e);
        }
    }

    @PostMapping("/v1/apps/{appId}/chat")
    public JsonNode chat(@PathVariable("appId") String appId,
                         @RequestHeader(value = "Authorization", required = false) String authorization,
                         @RequestBody JsonNode input) {
        String tenant = authorize(appId, authorization);
        try {
            PlatformTenantContext.set(tenant);
            try { return runtime.chatApplication(appId, input); }
            finally { PlatformTenantContext.clear(); }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Could not read AI application", e);
        }
    }

    @PostMapping(value = "/v1/apps/{appId}/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public StreamingResponseBody stream(@PathVariable("appId") String appId,
                                        @RequestHeader(value = "Authorization", required = false) String authorization,
                                        @RequestBody JsonNode input) {
        String tenant = authorize(appId, authorization);
        StreamingResponseBody stream;
        PlatformTenantContext.set(tenant);
        try { stream = runtime.streamApplication(appId, input); }
        finally { PlatformTenantContext.clear(); }
        return output -> {
            PlatformTenantContext.set(tenant);
            try { stream.writeTo(output); }
            finally { PlatformTenantContext.clear(); }
        };
    }

    private String authorize(String appId, String authorization) {
        PlatformRecord stored = records.findOne("aiapps", appId);
        if (stored == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "AI 应用不存在");
        try {
            JsonNode app = json.readTree(stored.payload());
            String hash = app.path("apiKeyHash").asText("");
            if (hash.isBlank() || authorization == null || !authorization.startsWith("Bearer ")
                    || !MessageDigest.isEqual(hash.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    digest(authorization.substring(7)).getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "AI 应用 API Key 无效");
            if (!"PUBLISHED".equals(app.path("status").asText()))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "AI 应用尚未发布");
            return app.path("tenantId").asText("default");
        } catch (ResponseStatusException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException("Could not read AI application", e); }
    }

    private String digest(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    public record IssuedKey(String key, String prefix, String issuedAt) {}
}
