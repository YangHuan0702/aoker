package com.aoker.platform.ai;

import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.aoker.platform.security.PlatformAuthenticationFilter;
import com.aoker.platform.security.PlatformSessionController;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiAccessTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformRecordMapper records = mock(PlatformRecordMapper.class);
    private final AiRuntimeController runtime = mock(AiRuntimeController.class);
    private final AiApplicationAccessController apps = new AiApplicationAccessController(records, json, runtime);

    @Test
    void protectedApisRequireConfiguredTokenOrActiveSession() throws Exception {
        var controller = new PlatformSessionController("admin");
        var filter = new PlatformAuthenticationFilter(controller, json);
        var req = mock(HttpServletRequest.class);
        var res = mock(HttpServletResponse.class);
        var chain = mock(FilterChain.class);
        when(res.getOutputStream()).thenReturn(mock(ServletOutputStream.class));
        for (String path : new String[]{"/api/ai/chat/completions", "/api/gateway/routes", "/api/platform/apps"}) {
            when(req.getServletPath()).thenReturn(path);
            filter.doFilter(req, res, chain);
        }
        verify(res, times(3)).setStatus(401);
        new PlatformAuthenticationFilter(new PlatformSessionController(""), json).doFilter(req, res, chain);
        verify(res).setStatus(503);
        verifyNoInteractions(chain);
        when(req.getHeader("Authorization")).thenReturn("Bearer admin");
        filter.doFilter(req, res, chain);
        verify(chain).doFilter(req, res);
        when(req.getHeader("Authorization")).thenReturn(null);
        var session = mock(HttpSession.class);
        when(req.getSession()).thenReturn(session);
        doAnswer(i -> { when(session.getAttribute(i.getArgument(0))).thenReturn(i.getArgument(1)); return null; })
                .when(session).setAttribute(anyString(), any());
        controller.login(new PlatformSessionController.LoginRequest("admin"), req);
        when(req.getSession(false)).thenReturn(session);
        filter.doFilter(req, res, chain);
        verify(chain, times(2)).doFilter(req, res);
        controller.logout(req);
        verify(session).invalidate();
        when(req.getSession(false)).thenReturn(null);
        for (String path : new String[]{"/api/auth/session", "/v1/apps/demo/chat"}) {
            when(req.getServletPath()).thenReturn(path);
            filter.doFilter(req, res, chain);
        }
        verify(chain, times(4)).doFilter(req, res);
    }

    @Test
    void keyRotationInvalidatesOldKeyAndRequiresPublishedApp() throws Exception {
        var row = new AtomicReference<>(new PlatformRecord("aiapps", "demo", "{\"id\":\"demo\",\"status\":\"DRAFT\"}"));
        when(records.lockOne("aiapps", "demo")).thenAnswer(i -> row.get());
        when(records.findOne("aiapps", "demo")).thenAnswer(i -> row.get());
        when(records.upsert(any())).thenAnswer(i -> { row.set(i.getArgument(0)); return 1; });
        String key = apps.rotateKey("demo").key();
        assertFalse(row.get().payload().contains(key));
        var input = json.createObjectNode();
        assertEquals(401, assertThrows(ResponseStatusException.class, () -> apps.chat("demo", null, input)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> apps.chat("demo", "Bearer " + key, input)).getStatusCode().value());
        row.set(new PlatformRecord("aiapps", "demo", row.get().payload().replace("DRAFT","PUBLISHED")));
        apps.chat("demo", "Bearer " + key, input);
        apps.rotateKey("demo");
        assertEquals(401, assertThrows(ResponseStatusException.class, () -> apps.chat("demo", "Bearer " + key, input)).getStatusCode().value());
        verify(runtime).chatApplication("demo", input);
    }

    @Test
    void viewerAndEditorReceiveTheirConfiguredRoles() throws Exception {
        var controller = new PlatformSessionController("admin", "editor", "viewer");
        var filter = new PlatformAuthenticationFilter(controller, json);
        var request = mock(jakarta.servlet.http.HttpServletRequest.class);
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);
        var chain = mock(jakarta.servlet.FilterChain.class);
        when(response.getOutputStream()).thenReturn(mock(jakarta.servlet.ServletOutputStream.class));
        when(request.getServletPath()).thenReturn("/api/platform/aiapps/demo");
        when(request.getMethod()).thenReturn("PATCH");
        when(request.getHeader("Authorization")).thenReturn("Bearer viewer");
        filter.doFilter(request, response, chain);
        verify(response).setStatus(403);
        when(request.getHeader("Authorization")).thenReturn("Bearer editor");
        filter.doFilter(request, response, chain);
        verify(chain).doFilter(request, response);
        when(request.getServletPath()).thenReturn("/api/platform/users");
        filter.doFilter(request, response, chain);
        verify(response, times(2)).setStatus(403);
        when(request.getHeader("Authorization")).thenReturn("Bearer admin");
        filter.doFilter(request, response, chain);
        verify(chain, times(2)).doFilter(request, response);
    }

    @Test
    void tenantSpecificTokensCarryTenantScopeThroughAuthenticatedRequests() throws Exception {
        var sessions = new com.aoker.platform.security.PlatformSessionController("", "", "", "default",
                "{\"alpha-key\":{\"tenantId\":\"alpha\",\"role\":\"PLATFORM_ADMIN\"},\"beta-key\":{\"tenantId\":\"beta\",\"role\":\"PLATFORM_EDITOR\"}}", json);
        var filter = new PlatformAuthenticationFilter(sessions, json);
        var request = mock(jakarta.servlet.http.HttpServletRequest.class);
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);
        var chain = mock(jakarta.servlet.FilterChain.class);
        when(request.getServletPath()).thenReturn("/api/platform/aiapps");
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeader("Authorization")).thenReturn("Bearer alpha-key");
        doAnswer(invocation -> { assertEquals("alpha", com.aoker.platform.security.PlatformTenantContext.current()); return null; })
                .when(chain).doFilter(request, response);
        filter.doFilter(request, response, chain);
        assertNull(com.aoker.platform.security.PlatformTenantContext.current());
        when(request.getHeader("Authorization")).thenReturn("Bearer beta-key");
        assertEquals("PLATFORM_EDITOR", sessions.session(request).role());
        assertEquals("beta", sessions.session(request).tenantId());
    }

    @Test
    void gatewayRouteTokenUsesDedicatedUnscopedDataPlaneIdentity() throws Exception {
        var sessions = new com.aoker.platform.security.PlatformSessionController("", "", "", "route-secret", "default", "", json);
        var filter = new PlatformAuthenticationFilter(sessions, json);
        var request = mock(jakarta.servlet.http.HttpServletRequest.class);
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);
        var chain = mock(jakarta.servlet.FilterChain.class);
        when(request.getServletPath()).thenReturn("/api/gateway/routes/published");
        when(request.getHeader("Authorization")).thenReturn("Bearer route-secret");
        doAnswer(invocation -> { assertNull(com.aoker.platform.security.PlatformTenantContext.current()); return null; })
                .when(chain).doFilter(request, response);
        filter.doFilter(request, response, chain);
        verify(chain).doFilter(request, response);
    }

    @Test
    void recordMapperEnforcesTenantVisibilityAndPreventsCrossTenantUpserts() {
        var scoped = mock(PlatformRecordMapper.class, org.mockito.Answers.CALLS_REAL_METHODS);
        var alpha = new PlatformRecord("aiapps", "same-id", "{\"id\":\"same-id\",\"tenantId\":\"alpha\"}");
        var beta = new PlatformRecord("aiapps", "same-id", "{\"id\":\"same-id\",\"tenantId\":\"beta\"}");
        when(scoped.findAllRaw(eq("aiapps"), any())).thenReturn(java.util.List.of(alpha));
        when(scoped.findOneRaw(eq("aiapps"), eq("same-id"), any())).thenReturn(null);
        when(scoped.findOneRaw(eq("aiapps"), eq("same-id"), isNull())).thenReturn(beta);
        com.aoker.platform.security.PlatformTenantContext.set("alpha");
        try {
            assertEquals(java.util.List.of(alpha), scoped.findAll("aiapps"));
            assertNull(scoped.findOne("aiapps", "same-id"));
            assertThrows(SecurityException.class, () -> scoped.upsert(new PlatformRecord("aiapps", "same-id", "{\"id\":\"same-id\"}")));
            verify(scoped, never()).upsertRaw(any(), any());
        } finally { com.aoker.platform.security.PlatformTenantContext.clear(); }
    }
}
