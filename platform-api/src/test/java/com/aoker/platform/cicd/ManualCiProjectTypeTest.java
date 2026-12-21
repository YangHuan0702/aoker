package com.aoker.platform.cicd;

import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ManualCiProjectTypeTest {
    @Test
    void listActionSendsCanonicalProjectTypeInActualJenkinsFormForBothComponents() throws Exception {
        for (String component : List.of("frontend", "backend")) {
            verifyManualCiForm(component);
        }
    }

    private void verifyManualCiForm(String component) throws Exception {
        ObjectMapper json = new ObjectMapper();
        String appId = "report-" + component;
        String repository = "https://gitee.com/team/" + appId + ".git";
        ObjectNode data = json.createObjectNode().put("id", "b1").put("appId", appId)
                .put("systemId", "report").put("component", component).put("status", "BUILDING")
                .put("repositoryUrl", repository).put("branch", "main");
        BuildWorkflowPolicy.initialize(data);
        for (var step : data.path("progress")) {
            if ("AI".equals(step.path("phase").asText())) ((ObjectNode) step).put("status", "SUCCESS");
        }
        data.putArray("todos").addObject().put("id", "feature").put("status", "DONE");
        data.putObject("checksEvidence").put("commit", "a".repeat(40)).put("exitCode", 0)
                .put("cleanWorktree", true).put("completedAt", "2026-12-21T00:00:00Z")
                .putArray("command").add("test");
        AtomicReference<PlatformRecord> stored = new AtomicReference<>(new PlatformRecord("builds", "b1", data.toString()));
        PlatformRecordMapper records = mock(PlatformRecordMapper.class);
        when(records.lockOne("builds", "b1")).thenAnswer(call -> stored.get());
        when(records.findOne("apps", appId)).thenReturn(new PlatformRecord("apps", appId,
                json.createObjectNode().put("id", appId).put("component", component).put("systemId", "report")
                        .put("repositoryUrl", repository).toString()));
        when(records.upsert(any())).thenAnswer(call -> { stored.set(call.getArgument(0)); return 1; });
        AtomicReference<Map<String, String>> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/job/common-ci/api/json", exchange -> {
            byte[] body = "{\"property\":[{\"parameterDefinitions\":[{\"name\":\"PROJECT_TYPE\"}]}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/job/common-ci/buildWithParameters", exchange -> {
            Map<String, String> form = new LinkedHashMap<>();
            for (String field : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
                String[] pair = field.split("=", 2);
                form.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
            }
            received.set(form);
            exchange.getResponseHeaders().add("Location", "/queue/item/1/");
            exchange.sendResponseHeaders(201, -1);
            exchange.close();
        });
        server.start();
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            JenkinsClient jenkins = new JenkinsClient(RestClient.builder(), origin + "/job/common-ci/buildWithParameters",
                    origin + "/job/common-cd/buildWithParameters", "test-user", "test-token");
            var cdParameters = new CdParameters("harbor.test", "library", "default", 1, 80, 8080, 0);
            var poller = new CiCdPoller(records, jenkins, cdParameters, json, new ApplicationIdentity(records, json),
                    mock(GatewayPublisher.class), mock(PlatformTransactionManager.class));
            ObjectNode result = new BuildPipelineController(poller).runStage("b1", "CI");
            assertEquals("CI_QUEUED", result.path("status").asText());
            assertEquals(Map.of("GIT_URL", repository, "GIT_BRANCH", "main", "APP_NAME", appId,
                    "IMAGE_TAG", "a".repeat(40), "GIT_COMMIT", "a".repeat(40), "PROJECT_TYPE", component), received.get());
            assertEquals(component, result.at("/ci/projectType").asText());
        } finally {
            server.stop(0);
        }
    }
}
