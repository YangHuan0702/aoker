package com.aoker.platform.cicd;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record BuildPushRequest(
        @NotBlank @Pattern(regexp = "[a-fA-F0-9]{40}|[a-fA-F0-9]{64}") String commit,
        String branch, String repositoryUrl, String imageTag, String systemId, String appId, String message) {}
