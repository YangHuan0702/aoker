package com.aoker.executor;

import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@RestController
@RequestMapping("/internal/executions")
public class ExecutionController {
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final DockerExecutionService service;
    private final String token;

    public ExecutionController(DockerExecutionService service,
                               @Value("${executor.token:}") String token) {
        this.service = service; this.token = token;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> submit(@RequestHeader(value = "Authorization", required = false) String authorization,
                                      @Valid @RequestBody ExecutionRequest request) {
        authorize(authorization);
        pool.submit(() -> service.execute(request));
        return Map.of("buildId", request.buildId(), "status", "ACCEPTED");
    }

    private void authorize(String authorization) {
        if (!token.isBlank() && !("Bearer " + token).equals(authorization))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid platform token");
    }
}
