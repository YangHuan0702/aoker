package com.aoker.gateway;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.event.RefreshRoutesEvent;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.route.RouteDefinitionLocator;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

/** Loads only published routes from the control plane; a short refresh interval keeps instances convergent. */
@Component
@EnableScheduling
public class PlatformRouteLocator implements RouteDefinitionLocator {
    private final WebClient client;
    private final ApplicationEventPublisher events;

    public PlatformRouteLocator(WebClient.Builder builder,
                                ApplicationEventPublisher events,
                                @Value("${platform.control-plane-url:http://localhost:8080}") String controlPlaneUrl,
                                @Value("${PLATFORM_ROUTE_TOKEN:${PLATFORM_TOKEN:}}") String token) {
        if (!token.isBlank()) builder.defaultHeaders(headers -> headers.setBearerAuth(token));
        this.client = builder.baseUrl(controlPlaneUrl).build();
        this.events = events;
    }

    @Override
    public Flux<RouteDefinition> getRouteDefinitions() {
        return client.get().uri("/api/gateway/routes/published").retrieve().bodyToFlux(ControlPlaneRoute.class)
                .map(route -> {
                    RouteDefinition definition = new RouteDefinition();
                    definition.setId(route.id());
                    definition.setUri(java.net.URI.create(route.uri()));
                    definition.setOrder(route.order());
                    definition.setMetadata(java.util.Map.of("owner", route.owner(), "auth", route.auth()));
                    definition.getPredicates().add(predicate("Host", "_genkey_0", route.host()));
                    definition.getPredicates().add(predicate("Path", "_genkey_0", route.path()));
                    if (route.stripPrefix() > 0) {
                        var stripPrefix = new org.springframework.cloud.gateway.filter.FilterDefinition();
                        stripPrefix.setName("StripPrefix");
                        stripPrefix.addArg("parts", String.valueOf(route.stripPrefix()));
                        definition.getFilters().add(stripPrefix);
                    }
                    return definition;
                });
    }

    @Scheduled(fixedDelayString = "${platform.route-refresh-ms:10000}", initialDelayString = "${platform.route-refresh-ms:10000}")
    public void refresh() { events.publishEvent(new RefreshRoutesEvent(this)); }

    private static org.springframework.cloud.gateway.handler.predicate.PredicateDefinition predicate(String name, String key, String value) {
        org.springframework.cloud.gateway.handler.predicate.PredicateDefinition definition = new org.springframework.cloud.gateway.handler.predicate.PredicateDefinition();
        definition.setName(name);
        definition.addArg(key, value);
        return definition;
    }

    private record ControlPlaneRoute(String id, String host, String path, String uri, int order,
                                     boolean auth, boolean enabled, int rate, int retries,
                                     boolean circuitBreaker, String status, String owner, int stripPrefix) { }
}
