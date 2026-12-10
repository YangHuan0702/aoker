package com.aoker.platform.executor;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.util.Map;

/** Request accepted from the AI workflow to start an isolated Docker deployment. */
public record ExecutorJob(
        String buildId,
        @NotBlank String appId,
        String appName,
        @NotBlank String repositoryUrl,
        String branch,
        @NotBlank String commit,
        String deploymentName,
        String projectPath,
        String dockerfile,
        String imageName,
        @Positive Integer containerPort,
        Integer hostPort,
        String healthPath,
        String gatewayHost,
        String gatewayPath,
        String routeId,
        String owner,
        Map<String, String> environment) {

    public String effectiveBranch() { return branch == null || branch.isBlank() ? "main" : branch; }
    public String effectiveProjectPath() { return projectPath == null || projectPath.isBlank() ? "." : projectPath; }
    public String effectiveDockerfile() { return dockerfile == null || dockerfile.isBlank() ? "Dockerfile" : dockerfile; }
    public String effectiveGatewayPath() { return gatewayPath == null || gatewayPath.isBlank() ? "/" : gatewayPath; }
    public String effectiveHealthPath() { return healthPath == null || healthPath.isBlank() ? "/healthz" : healthPath; }
    public int effectiveContainerPort() { return containerPort == null ? 8080 : containerPort; }
    public String effectiveOwner() { return owner == null || owner.isBlank() ? "executor" : owner; }
}
