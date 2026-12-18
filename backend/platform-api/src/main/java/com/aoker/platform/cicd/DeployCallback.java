package com.aoker.platform.cicd;

import com.fasterxml.jackson.databind.JsonNode;

public record DeployCallback(String eventId, String level, String stepId, String message,
                             String status, String timestamp, Integer exitCode,
                             Long durationMs, JsonNode request, Object response, String attemptId) {}
