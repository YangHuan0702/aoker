package com.aoker.platform.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;

@RestController
@RequestMapping("/api/auth/session")
public class PlatformSessionController {
    private static final String ADMIN = "aoker.adminUntil";
    private final String platformToken;
    private final String editorToken;
    private final String viewerToken;
    private final String routeToken;
    private final String defaultTenant;
    private final Map<String, Identity> tenantTokens = new LinkedHashMap<>();

    public PlatformSessionController(@Value("${platform.ci.api-token:${PLATFORM_TOKEN:}}") String platformToken,
                                     @Value("${platform.ci.editor-token:}") String editorToken,
                                     @Value("${platform.ci.viewer-token:}") String viewerToken,
                                     @Value("${platform.ci.route-token:}") String routeToken,
                                     @Value("${platform.ci.tenant-id:default}") String defaultTenant,
                                     @Value("${platform.ci.tenant-tokens:}") String configuredTenants,
                                     ObjectMapper json) {
        this.platformToken = platformToken == null ? "" : platformToken;
        this.editorToken = editorToken == null ? "" : editorToken;
        this.viewerToken = viewerToken == null ? "" : viewerToken;
        this.routeToken = routeToken == null ? "" : routeToken;
        this.defaultTenant = defaultTenant == null || defaultTenant.isBlank() ? "default" : defaultTenant;
        try {
            if (configuredTenants != null && !configuredTenants.isBlank()) {
                var root = json.readTree(configuredTenants);
                if (!root.isObject()) throw new IllegalArgumentException("PLATFORM_TENANT_TOKENS must be a JSON object");
                root.fields().forEachRemaining(entry -> {
                    String tenant = entry.getValue().path("tenantId").asText("");
                    String role = entry.getValue().path("role").asText("");
                    if (!tenant.matches("[A-Za-z0-9_-]{1,96}") || !Set.of("PLATFORM_ADMIN", "PLATFORM_EDITOR", "PLATFORM_VIEWER").contains(role))
                        throw new IllegalArgumentException("PLATFORM_TENANT_TOKENS entries require tenantId and a supported role");
                    tenantTokens.put(entry.getKey(), new Identity(role, tenant));
                });
            }
        } catch (Exception e) { throw new IllegalArgumentException("Invalid PLATFORM_TENANT_TOKENS configuration", e); }
    }

    public PlatformSessionController(String platformToken) { this(platformToken, "", "", "", "default", "", new ObjectMapper()); }
    public PlatformSessionController(String platformToken, String editorToken, String viewerToken) {
        this(platformToken, editorToken, viewerToken, "", "default", "", new ObjectMapper());
    }
    public PlatformSessionController(String platformToken, String editorToken, String viewerToken,
                                     String defaultTenant, String configuredTenants, ObjectMapper json) {
        this(platformToken, editorToken, viewerToken, "", defaultTenant, configuredTenants, json);
    }

    @PostMapping
    public ResponseEntity<SessionState> login(@RequestBody LoginRequest request, HttpServletRequest servletRequest) {
        Identity identity = request == null ? null : identity(request.token());
        if (!platformTokenConfigured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "平台访问令牌尚未配置");
        if (identity == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "平台访问令牌无效");
        var previous = servletRequest.getSession(false);
        if (previous != null) previous.invalidate();
        var session = servletRequest.getSession();
        session.setAttribute(ADMIN, System.currentTimeMillis() + Duration.ofHours(8).toMillis());
        session.setAttribute("aoker.role", identity.role());
        session.setAttribute("aoker.tenant", identity.tenantId());
        return ResponseEntity.ok(new SessionState(true, identity.role(), identity.tenantId()));
    }

    @GetMapping
    public SessionState session(HttpServletRequest request) {
        Identity identity = identity(request);
        return new SessionState(identity != null, identity == null ? null : identity.role(), identity == null ? null : identity.tenantId());
    }

    @DeleteMapping
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) session.invalidate();
        return ResponseEntity.noContent().build();
    }

    boolean authenticated(HttpServletRequest request) { return identity(request) != null; }
    String role(HttpServletRequest request) { Identity identity = identity(request); return identity == null ? null : identity.role(); }
    String tenantId(HttpServletRequest request) { Identity identity = identity(request); return identity == null ? null : identity.tenantId(); }

    private Identity identity(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) return identity(authorization.substring(7));
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(ADMIN) instanceof Long until) || until <= System.currentTimeMillis()) return null;
        Object role = session.getAttribute("aoker.role"), tenant = session.getAttribute("aoker.tenant");
        return role instanceof String r && tenant instanceof String t ? new Identity(r, t) : null;
    }

    private Identity identity(String token) {
        if (token == null) return null;
        if (!platformToken.isBlank() && equal(platformToken, token)) return new Identity("PLATFORM_ADMIN", defaultTenant);
        if (!editorToken.isBlank() && equal(editorToken, token)) return new Identity("PLATFORM_EDITOR", defaultTenant);
        if (!viewerToken.isBlank() && equal(viewerToken, token)) return new Identity("PLATFORM_VIEWER", defaultTenant);
        if (!routeToken.isBlank() && equal(routeToken, token)) return new Identity("PLATFORM_ADMIN", null);
        for (var entry : tenantTokens.entrySet()) if (equal(entry.getKey(), token)) return entry.getValue();
        return null;
    }

    boolean platformTokenConfigured() { return !platformToken.isBlank() || !editorToken.isBlank() || !viewerToken.isBlank() || !routeToken.isBlank() || !tenantTokens.isEmpty(); }
    static boolean equal(String expected, String actual) {
        return actual != null && MessageDigest.isEqual(expected.getBytes(java.nio.charset.StandardCharsets.UTF_8), actual.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private record Identity(String role, String tenantId) { }
    public record LoginRequest(String token) { }
    public record SessionState(boolean authenticated, String role, String tenantId) { }
}
