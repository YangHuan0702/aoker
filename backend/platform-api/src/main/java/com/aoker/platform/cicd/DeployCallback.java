package com.aoker.platform.cicd;

import java.util.Map;

public record DeployCallback(String eventId, String level, String stepId, String message,
                             String status, String timestamp, Integer exitCode,
                             Long durationMs, Map<String, Object> request, Object response) {}
