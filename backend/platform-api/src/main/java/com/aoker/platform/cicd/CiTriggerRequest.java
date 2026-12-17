package com.aoker.platform.cicd;

import jakarta.validation.constraints.NotBlank;

public record CiTriggerRequest(
        @NotBlank String gitUrl,
        @NotBlank String gitBranch,
        @NotBlank String appName,
        @NotBlank String imageTag,
        String systemId,
        String appId) {}
