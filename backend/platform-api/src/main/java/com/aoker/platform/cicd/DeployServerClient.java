package com.aoker.platform.cicd;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class DeployServerClient {
    private final RestClient http; private final String baseUrl; private final String token;
    public DeployServerClient(RestClient.Builder builder,
                              @Value("${platform.deploy-server.url:http://localhost:8091}") String baseUrl,
                              @Value("${platform.deploy-server.token:${PLATFORM_TOKEN:}}") String token) {
        this.http=builder.build(); this.baseUrl=baseUrl.replaceAll("/$", ""); this.token=token;
    }
    public Result deploy(Object body) {
        var request=http.post().uri(baseUrl+"/api/deployments").contentType(MediaType.APPLICATION_JSON).body(body);
        if (!token.isBlank()) request.header("Authorization", "Bearer "+token);
        var response=request.retrieve().toEntity(String.class);
        return new Result(response.getStatusCode().value(), response.getBody());
    }
    public record Result(int status, String body) {}
}
