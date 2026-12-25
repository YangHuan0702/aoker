package com.aoker.platform.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class PlatformAuthenticationFilter extends OncePerRequestFilter {
    private final PlatformSessionController sessions;
    private final ObjectMapper json;

    public PlatformAuthenticationFilter(PlatformSessionController sessions, ObjectMapper json) {
        this.sessions = sessions;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path.isEmpty()) path = request.getRequestURI().substring(request.getContextPath().length());
        return path.equals("/api/auth/session") || path.startsWith("/v1/apps/")
                || path.startsWith("/actuator/") || path.equals("/error");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String role = sessions.role(request);
        if (role != null && allowed(role, request)) {
            PlatformTenantContext.set(sessions.tenantId(request));
            try { chain.doFilter(request, response); }
            finally { PlatformTenantContext.clear(); }
            return;
        }
        response.setStatus(role == null
                ? (sessions.platformTokenConfigured() ? HttpServletResponse.SC_UNAUTHORIZED : HttpServletResponse.SC_SERVICE_UNAVAILABLE)
                : HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), java.util.Map.of("message", role == null
                ? (sessions.platformTokenConfigured() ? "请先登录 AI 中台控制台" : "平台管理员令牌尚未配置")
                : "当前角色无权执行此操作"));
    }

    private boolean allowed(String role, HttpServletRequest request) {
        if (role.equals("PLATFORM_ADMIN")) return true;
        String path = request.getServletPath();
        if (path.contains("/platform/users") || path.contains("/platform/quotas") || path.contains("/platform/audit")
                || path.contains("/platform/tool_approvals") || path.contains("/platform/tool-approvals")) return false;
        if (path.startsWith("/api/platform/aiapps/") && path.endsWith("/api-key")) return false;
        if (request.getMethod().equals("GET") || request.getMethod().equals("HEAD") || request.getMethod().equals("OPTIONS")) return true;
        if (!role.equals("PLATFORM_EDITOR")) return false;
        return (path.startsWith("/api/platform/models") || path.startsWith("/api/platform/aiapps")
                || path.startsWith("/api/platform/knowledge") || path.startsWith("/api/platform/documents")
                || path.startsWith("/api/platform/tools") || path.startsWith("/api/platform/mcps") || path.startsWith("/api/platform/evals")
                || path.startsWith("/api/ai/")) && !path.endsWith("/api-key");
    }
}
