package com.aoker.platform.executor;

public record ExecutorEvent(String stepId, String level, String message, String timestamp) { }
