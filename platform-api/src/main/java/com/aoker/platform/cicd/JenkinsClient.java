package com.aoker.platform.cicd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Map;

@Component
public class JenkinsClient {
    private final RestClient http;
    private final ObjectMapper json;
    private final String buildUrl;
    private final String token;

    public JenkinsClient(RestClient.Builder builder, ObjectMapper json,
                         @Value("${platform.ci.jenkins-url:http://124.222.172.18:8080/job/common-ci/build}") String buildUrl,
                         @Value("${platform.ci.jenkins-token:yanghuan}") String token) {
        this.http = builder.build(); this.json = json; this.buildUrl = buildUrl; this.token = token;
    }

    public Result trigger(Map<String, String> parameters) {
        String body;
        try { body = json.writeValueAsString(parameters); } catch (Exception e) { throw new IllegalStateException(e); }
        var response = http.post().uri(buildUrl + "?token=" + token).contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().toEntity(String.class);
        return new Result(response.getStatusCode().value(), response.getHeaders().getFirst("Location"), response.getBody());
    }

    public Result get(String url) {
        var response = http.get().uri(url).retrieve().toEntity(String.class);
        return new Result(response.getStatusCode().value(), response.getHeaders().getFirst("Location"), response.getBody());
    }

    public record Result(int status, String location, String body) {}
}
