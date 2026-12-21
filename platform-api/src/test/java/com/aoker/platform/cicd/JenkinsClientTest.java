package com.aoker.platform.cicd;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JenkinsClientTest {
    private static final String USER = "test-user";
    private static final String TOKEN = "test-api-token";
    private final List<Request> requests = new ArrayList<>();
    private HttpServer server;
    private String baseUrl;
    private int responseStatus = 201;
    private boolean projectTypeRegistered = true;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            if (exchange.getRequestMethod().equals("POST")) exchange.getResponseHeaders().add("Location", "/queue/item/1/");
            boolean metadata = exchange.getRequestURI().getPath().equals("/job/common-ci/api/json");
            String response = metadata && projectTypeRegistered
                    ? "{\"property\":[{\"parameterDefinitions\":[{\"name\":\"PROJECT_TYPE\"}]}]}" : "{}";
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(metadata && responseStatus == 201 ? 200 : responseStatus, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private JenkinsClient client(String endpoint) {
        return new JenkinsClient(RestClient.builder(), baseUrl + endpoint, baseUrl + "/job/common-cd/buildWithParameters", USER, TOKEN);
    }

    private String authorization() {
        return "Basic " + Base64.getEncoder().encodeToString((USER + ":" + TOKEN).getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void triggerUsesParameterizedEndpointBasicAuthenticationAndEncodedForm() {
        Map<String, String> parameters = Map.of("GIT_URL", "https://gitee.com/team/report.git?x=a&label=中文",
                "GIT_BRANCH", "feature/csv + export", "GIT_COMMIT", "a".repeat(40),
                "APP_NAME", "report-frontend", "IMAGE_TAG", "v2", "PROJECT_TYPE", "frontend");
        JenkinsClient.Result result = client("/job/common-ci/buildWithParameters").trigger(parameters);
        assertEquals(201, result.status());
        assertEquals(baseUrl + "/queue/item/1/", result.location());
        assertEquals(2, requests.size());
        assertEquals("GET", requests.getFirst().method());
        assertTrue(requests.getFirst().path().startsWith("/job/common-ci/api/json?tree="));
        assertEquals(authorization(), requests.getFirst().authorization());
        Request request = requests.getLast();
        assertEquals("POST", request.method());
        assertEquals("/job/common-ci/buildWithParameters", request.path());
        assertEquals(authorization(), request.authorization());
        assertTrue(request.contentType().startsWith("application/x-www-form-urlencoded"));
        Map<String, String> received = new LinkedHashMap<>();
        for (String field : request.body().split("&")) {
            String[] pair = field.split("=", 2);
            received.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        assertEquals(parameters, received);
        assertFalse(request.path().contains("token="));
        assertFalse(request.body().contains(TOKEN));
    }

    @Test
    void unregisteredProjectTypePreventsBuildSubmission() {
        projectTypeRegistered = false;
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client("/job/common-ci/buildWithParameters").trigger(Map.of("PROJECT_TYPE", "frontend")));
        assertTrue(error.getMessage().contains("尚未注册 PROJECT_TYPE"));
        assertEquals(1, requests.size());
        assertEquals("GET", requests.getFirst().method());
    }

    @Test
    void missingOrInvalidProjectTypeDoesNotContactJenkins() {
        for (Map<String, String> parameters : List.of(Map.<String, String>of(), Map.of("PROJECT_TYPE", "Backend"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> client("/job/common-ci/buildWithParameters").trigger(parameters));
        }
        assertTrue(requests.isEmpty());
    }

    @Test
    void projectTypeIsCheckedAgainAfterJobConfigurationChanges() {
        JenkinsClient client = client("/job/common-ci/buildWithParameters");
        client.trigger(Map.of("PROJECT_TYPE", "frontend"));
        projectTypeRegistered = false;
        assertThrows(IllegalStateException.class, () -> client.trigger(Map.of("PROJECT_TYPE", "frontend")));
        assertEquals(1, requests.stream().filter(request -> request.method().equals("POST")).count());
    }

    @Test
    void oldBuildEndpointIsNormalized() {
        client("/job/common-ci/build").trigger(Map.of("APP_NAME", "report", "PROJECT_TYPE", "backend"));
        assertEquals("/job/common-ci/buildWithParameters", requests.getLast().path());
    }

    @Test
    void queueAndBuildQueriesAlsoUseAuthentication() {
        responseStatus = 200;
        JenkinsClient client = client("/job/common-ci/buildWithParameters");
        client.get(baseUrl + "/queue/item/1/api/json");
        client.get(baseUrl + "/job/common-ci/12/api/json");
        assertEquals(2, requests.size());
        for (Request request : requests) {
            assertEquals("GET", request.method());
            assertEquals(authorization(), request.authorization());
            assertEquals("", request.body());
        }
    }

    @Test
    void missingCredentialsFailBeforeNetworkRequest() {
        for (String[] credentials : List.of(new String[]{"", TOKEN}, new String[]{USER, ""})) {
            JenkinsClient client = new JenkinsClient(RestClient.builder(), baseUrl + "/job/common-ci/buildWithParameters", baseUrl + "/job/common-cd/buildWithParameters",
                    credentials[0], credentials[1]);
            assertThrows(IllegalStateException.class, () -> client.trigger(Map.of("APP_NAME", "report", "PROJECT_TYPE", "backend")));
        }
        assertTrue(requests.isEmpty());
    }

    @Test
    void statusQueryDoesNotSendCredentialsToAnotherOrigin() {
        assertThrows(IllegalArgumentException.class, () -> client("/job/common-ci/buildWithParameters")
                .get("http://other.example.com/queue/item/1/api/json"));
        assertTrue(requests.isEmpty());
    }

    @Test
    void authenticationFailureIsReportedWithoutTokenInUrl() {
        responseStatus = 403;
        HttpClientErrorException error = assertThrows(HttpClientErrorException.class,
                () -> client("/job/common-ci/buildWithParameters").trigger(Map.of("APP_NAME", "report", "PROJECT_TYPE", "backend")));
        assertEquals(403, error.getStatusCode().value());
        assertFalse(error.getMessage().contains(TOKEN));
        assertFalse(requests.getFirst().path().contains(TOKEN));
    }

    @Test
    void cdUsesSeparateJobWithExactlySevenFormParameters() {
        var parameters = Map.of("APP_NAME", "report-backend", "IMAGE_TAG", "v2", "HARBOR_HOST", "124.222.172.18:80",
                "HARBOR_PROJECT", "library", "NAMESPACE", "default", "REPLICAS", "1", "CONTAINER_PORT", "8080");
        client("/job/common-ci/buildWithParameters").triggerCd(parameters);
        Request request = requests.getFirst();
        assertEquals("/job/common-cd/buildWithParameters", request.path());
        assertEquals(authorization(), request.authorization());
        Map<String, String> actual = new LinkedHashMap<>();
        for (String field : request.body().split("&")) {
            String[] pair = field.split("=", 2);
            actual.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        assertEquals(parameters, actual);
    }

    private record Request(String method, String path, String authorization, String contentType, String body) {}
}
