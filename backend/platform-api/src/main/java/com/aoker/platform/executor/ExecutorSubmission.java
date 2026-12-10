package com.aoker.platform.executor;

import java.util.Map;

/** Payload sent from the control plane to the Executor service. */
public record ExecutorSubmission(
        String buildId,
        String appId,
        String appName,
        String repositoryUrl,
        String branch,
        String commit,
        String projectPath,
        String dockerfile,
        String imageName,
        int containerPort,
        Integer hostPort,
        String healthPath,
        String gatewayHost,
        String gatewayPath,
        String owner,
        Map<String, String> environment,
        String callbackUrl) {
}
