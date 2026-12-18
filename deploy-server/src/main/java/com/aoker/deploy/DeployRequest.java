package com.aoker.deploy;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record DeployRequest(
        @NotBlank String buildId,
        @NotBlank String appId,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9.-]{0,52}") String releaseName,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9.-]{0,62}") String namespace,
        @NotBlank String chart,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}") String imageTag,
        String callbackUrl,
        String systemId, String attemptId) {}
