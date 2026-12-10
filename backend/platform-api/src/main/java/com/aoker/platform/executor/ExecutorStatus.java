package com.aoker.platform.executor;

public record ExecutorStatus(
        String status,
        String image,
        String containerName,
        String serviceUri,
        String error,
        String hostPort, String resolvedCommit) { }
