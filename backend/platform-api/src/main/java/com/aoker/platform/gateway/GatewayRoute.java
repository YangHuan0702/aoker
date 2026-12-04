package com.aoker.platform.gateway;

public record GatewayRoute(String id, String host, String path, String uri, int order,
                           boolean auth, boolean enabled, int rate, int retries,
                           boolean circuitBreaker, String status, String owner, int stripPrefix) {}
