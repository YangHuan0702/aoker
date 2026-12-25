package com.aoker.platform.gateway;

public record GatewayRoute(String id, String host, String path, String uri, int order,
                           boolean auth, boolean enabled, int rate, int retries,
                           boolean circuitBreaker, String status, String owner, int stripPrefix, String tenantId) {
    public GatewayRoute(String id, String host, String path, String uri, int order,
                        boolean auth, boolean enabled, int rate, int retries,
                        boolean circuitBreaker, String status, String owner, int stripPrefix) {
        this(id, host, path, uri, order, auth, enabled, rate, retries, circuitBreaker, status, owner, stripPrefix, "default");
    }
}
