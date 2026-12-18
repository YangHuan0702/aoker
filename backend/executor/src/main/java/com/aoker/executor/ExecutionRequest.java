package com.aoker.executor;

import jakarta.validation.constraints.NotBlank;
import java.util.Map;

public record ExecutionRequest(
        @NotBlank String buildId,
        @NotBlank String appId,
        String appName,
        @NotBlank String repositoryUrl,
        String branch,
        @NotBlank String commit,
        String projectPath,
        String dockerfile,
        String imageName,
        Integer containerPort,
        Integer hostPort,
        String healthPath,
        String gatewayHost,
        String gatewayPath,
        String owner,
        Map<String, String> environment,
        @NotBlank String callbackUrl) { }
