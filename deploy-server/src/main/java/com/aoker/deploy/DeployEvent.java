package com.aoker.deploy;
public record DeployEvent(String eventId,String level,String stepId,String message,String status,String timestamp,Integer exitCode,Long durationMs,Object request,Object response,String attemptId) {}
