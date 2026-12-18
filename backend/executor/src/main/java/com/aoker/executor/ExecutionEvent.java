package com.aoker.executor;

public record ExecutionEvent(String stepId, String level, String message, String timestamp,
                             String eventId, String stageStatus, Integer exitCode, Long durationMs) { }
