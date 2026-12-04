package com.aoker.platform.gateway;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/gateway/routes")
public class GatewayRouteController {
    private final GatewayRouteMapper mapper;
    public GatewayRouteController(GatewayRouteMapper mapper) { this.mapper = mapper; }
    @GetMapping public List<GatewayRoute> list() { return mapper.findAll(); }
    @PutMapping("/{id}") public GatewayRoute save(@PathVariable("id") String id, @Valid @RequestBody GatewayRoute route) {
        if (!id.equals(route.id())) throw new IllegalArgumentException("route id mismatch");
        mapper.save(route); return mapper.findById(id);
    }
    /** Read by the gateway data plane; only published routes are returned. */
    @GetMapping("/published") public List<GatewayRoute> published() { return mapper.findAll().stream().filter(r -> "PUBLISHED".equals(r.status()) && r.enabled()).toList(); }
    @PostMapping("/publish") public List<GatewayRoute> publish() { mapper.publishAll(); return list(); }
    @PostMapping("/{id}/publish") public GatewayRoute publishOne(@PathVariable("id") String id) {
        if (mapper.publishOne(id) == 0) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Enabled route not found");
        return mapper.findById(id);
    }
}
