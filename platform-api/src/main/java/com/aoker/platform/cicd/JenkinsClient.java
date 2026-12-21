package com.aoker.platform.cicd;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.util.Map;
import java.util.Objects;

@Component
public class JenkinsClient {
    private final RestClient http;
    private final URI buildUri;
    private final URI cdUri;
    private final String username;
    private final String apiToken;

    public JenkinsClient(RestClient.Builder builder,
                         @Value("${platform.ci.jenkins-url:http://124.222.172.18:8080/job/common-ci/buildWithParameters}") String buildUrl,
                         @Value("${platform.cd.jenkins-url:http://124.222.172.18:8080/job/common-cd/buildWithParameters}") String cdUrl,
                         @Value("${platform.ci.jenkins-username:${JENKINS_USERNAME:}}") String username,
                         @Value("${platform.ci.jenkins-api-token:${JENKINS_API_TOKEN:${JENKINS_TOKEN:}}}") String apiToken) {
        this.http = builder.build();
        // Accept the previous configured endpoint while always sending a parameterized build.
        this.buildUri = URI.create(buildUrl.replaceFirst("/build/?$", "/buildWithParameters"));
        this.cdUri = URI.create(cdUrl.replaceFirst("/build/?$", "/buildWithParameters"));
        this.username = username;
        this.apiToken = apiToken;
    }

    public Result trigger(Map<String, String> parameters) {
        String projectType = parameters.get("PROJECT_TYPE");
        if (!"backend".equals(projectType) && !"frontend".equals(projectType)) {
            throw new IllegalArgumentException("Jenkins CI PROJECT_TYPE must be backend or frontend");
        }
        verifyProjectTypeParameter();
        return trigger(buildUri, parameters);
    }

    private void verifyProjectTypeParameter() {
        URI metadataUri = buildUri.resolve("api/json?tree=property%5BparameterDefinitions%5Bname%5D%5D");
        JsonNode metadata = http.get().uri(metadataUri).headers(this::authenticate).retrieve().body(JsonNode.class);
        if (metadata != null) {
            for (JsonNode property : metadata.path("property")) {
                for (JsonNode parameter : property.path("parameterDefinitions")) {
                    if ("PROJECT_TYPE".equals(parameter.path("name").asText())) return;
                }
            }
        }
        throw new IllegalStateException("Jenkins CI 任务尚未注册 PROJECT_TYPE 参数，请在任务配置中声明参数后重试，避免使用默认后端构建");
    }

    public Result triggerCd(Map<String, String> parameters) {
        return trigger(cdUri, parameters);
    }

    private Result trigger(URI endpoint, Map<String, String> parameters) {
        var form = new LinkedMultiValueMap<String, String>();
        parameters.forEach(form::add);
        var response = http.post().uri(endpoint).headers(this::authenticate)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().toEntity(String.class);
        String location = response.getHeaders().getFirst(HttpHeaders.LOCATION);
        if (location != null) location = endpoint.resolve(location).toString();
        return new Result(response.getStatusCode().value(), location, response.getBody());
    }

    public Result get(String url) {
        URI uri = buildUri.resolve(url);
        // Queue/build locations come from Jenkins; credentials stay on the configured origin.
        if (!sameOrigin(buildUri, uri) && !sameOrigin(cdUri, uri)) {
            throw new IllegalArgumentException("Jenkins status URL must use the configured Jenkins origin");
        }
        var response = http.get().uri(uri).headers(this::authenticate).retrieve().toEntity(String.class);
        return new Result(response.getStatusCode().value(), response.getHeaders().getFirst(HttpHeaders.LOCATION), response.getBody());
    }

    private void authenticate(HttpHeaders headers) {
        if (username == null || username.isBlank() || apiToken == null || apiToken.isBlank()) {
            throw new IllegalStateException("Configure JENKINS_USERNAME and JENKINS_API_TOKEN");
        }
        headers.setBasicAuth(username, apiToken);
    }

    private static boolean sameOrigin(URI configured, URI uri) {
        return Objects.equals(configured.getScheme(), uri.getScheme())
                && Objects.equals(configured.getHost(), uri.getHost()) && port(configured) == port(uri);
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equals(uri.getScheme()) ? 443 : 80;
    }

    public record Result(int status, String location, String body) {}
}
