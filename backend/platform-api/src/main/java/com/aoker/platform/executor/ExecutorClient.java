package com.aoker.platform.executor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class ExecutorClient {
    private final RestClient client;
    private final String baseUrl;
    private final String token;

    public ExecutorClient(RestClient.Builder builder,
                          @Value("${platform.executor.url:http://localhost:8090}") String baseUrl,
                          @Value("${platform.executor.token:}") String token) {
        this.client = builder.build();
        this.baseUrl = baseUrl.replaceAll("/$", "");
        this.token = token;
    }

    public void submit(ExecutorSubmission submission) {
        var request = client.post().uri(baseUrl + "/internal/executions")
                .contentType(MediaType.APPLICATION_JSON).body(submission);
        if (!token.isBlank()) request.header("Authorization", "Bearer " + token);
        request.retrieve().toBodilessEntity();
    }
}
