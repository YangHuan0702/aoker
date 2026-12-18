package com.aoker.executor;

public record ExecutionStatus(String status, String image, String containerName,
                              String serviceUri, String error, String hostPort, String resolvedCommit) { }
