package com.aoker.platform.gateway;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/gateway/routes")
public class GatewayRouteController {
    private final GatewayRouteMapper mapper;
    public GatewayRouteController(GatewayRouteMapper mapper) { this.mapper = mapper; }
    @GetMapping public List<GatewayRoute> list() { return mapper.findTenantRoutes(); }
    @PutMapping("/{id}") public GatewayRoute save(@PathVariable("id") String id, @Valid @RequestBody GatewayRoute route) {
        if (!id.equals(route.id())) throw new IllegalArgumentException("route id mismatch");
        var existing = mapper.findTenantRoute(id);
        if (existing == null && mapper.findById(id) != null && com.aoker.platform.security.PlatformTenantContext.current() != null)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Route not found");
        String tenant = com.aoker.platform.security.PlatformTenantContext.current();
        if (tenant != null) route = new GatewayRoute(route.id(), route.host(), route.path(), route.uri(), route.order(), route.auth(), route.enabled(), route.rate(), route.retries(), route.circuitBreaker(), route.status(), route.owner(), route.stripPrefix(), existing == null ? tenant : existing.tenantId());
        if (mapper.save(route) == 0) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Route not found");
        return mapper.findTenantRoute(id);
    }
    /** Read by the gateway data plane; only published routes are returned. */
    @GetMapping("/published") public List<GatewayRoute> published() { return mapper.findTenantRoutes().stream().filter(r -> "PUBLISHED".equals(r.status()) && r.enabled()).toList(); }
    @PostMapping("/publish") public List<GatewayRoute> publish() { mapper.publishTenantRoutes(); return list(); }
    @PostMapping("/{id}/publish") public GatewayRoute publishOne(@PathVariable("id") String id) {
        if (mapper.publishTenantRoute(id) == 0) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Enabled route not found");
        return mapper.findTenantRoute(id);
    }
}
