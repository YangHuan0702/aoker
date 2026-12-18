package com.aoker.platform.cicd;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class DeployServerClient {
    private final RestClient http; private final String baseUrl; private final String token; private final String agentToken;
    public DeployServerClient(RestClient.Builder builder,
                              @Value("${platform.deploy-server.url:http://43.136.81.102:8091}") String baseUrl,
                              @Value("${platform.deploy-server.token:${DEPLOY_SERVER_TOKEN:}}") String token,
                              @Value("${platform.ci.api-token:${PLATFORM_TOKEN:}}") String agentToken) {
        this.http=builder.build(); this.baseUrl=baseUrl.replaceAll("/$", ""); this.token=token; this.agentToken=agentToken;
    }
    public Result deploy(Object body) {
        if (token.isBlank() || token.equals(agentToken)) {
            throw new IllegalStateException("Configure a distinct DEPLOY_SERVER_TOKEN");
        }
        var request=http.post().uri(baseUrl+"/api/deployments").contentType(MediaType.APPLICATION_JSON).body(body);
        if (!token.isBlank()) request.header("Authorization", "Bearer "+token);
        var response=request.retrieve().toEntity(String.class);
        return new Result(response.getStatusCode().value(), response.getBody());
    }
    public record Result(int status, String body) {}
}
