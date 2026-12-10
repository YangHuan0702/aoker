package com.aoker.platform.executor;

public record ExecutorEvent(String stepId, String level, String message, String timestamp,
                            String eventId, String stageStatus, Integer exitCode, Long durationMs) { }
