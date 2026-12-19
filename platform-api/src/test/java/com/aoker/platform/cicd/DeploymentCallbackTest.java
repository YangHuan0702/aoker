package com.aoker.platform.cicd;

import com.aoker.platform.gateway.GatewayRoute;
import com.aoker.platform.gateway.GatewayRouteMapper;
import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DeploymentCallbackTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformRecordMapper records = mock(PlatformRecordMapper.class);
    private final GatewayRouteMapper routes = mock(GatewayRouteMapper.class);
    private final CiCdController controller = new CiCdController(records, mock(JenkinsClient.class),
            json, new ApplicationIdentity(records, json), "api", "callback");
    private PlatformRecord build = new PlatformRecord("builds", "b1", """
            {"id":"b1","appId":"demo","version":4,"namespace":"staging","status":"CD_RUNNING",
             "commit":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
             "ci":{"status":"SUCCESS","verifiedCommit":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
             "logs":[{"message":"build started"}]}
            """);

    @BeforeEach
    void persistBuildUpdates() {
        when(records.lockOne("builds", "b1")).thenAnswer(call -> build);
        when(records.findOne(eq("apps"), anyString())).thenAnswer(call -> {
            var app = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(build.payload());
            app.put("id", call.getArgument(1, String.class));
            return new PlatformRecord("apps", app.path("id").asText(), app.toString());
        });
        when(records.patch(eq("apps"), anyString(), anyString())).thenReturn(1);
        when(records.upsert(any(PlatformRecord.class))).thenAnswer(call -> {
            build = call.getArgument(0);
            return 1;
        });
    }

    private void publishQueuedGateway() {
        when(records.findAll("builds")).thenReturn(java.util.List.of(build));
        var identity = new ApplicationIdentity(records, json);
        var publisher = new GatewayPublisher(records, routes, json, identity);
        new CiCdPoller(records, mock(JenkinsClient.class), mock(DeployServerClient.class), json, identity,
                publisher, mock(org.springframework.transaction.PlatformTransactionManager.class)).poll();
    }

    @Test
    void successfulHealthCheckPublishesRouteAndVersionOnceOnReplay() throws Exception {
        when(routes.publishDeployment(any())).thenReturn(1);
        DeployCallback event = json.readValue("""
                {"eventId":"ready","status":"PUBLISHED","stepId":"helm-health","exitCode":0,
                 "request":["helm","status","demo"],"response":{"exitCode":0,"output":"ready"}}
                """, DeployCallback.class);
        controller.event("b1", "Bearer callback", event);
        assertEquals("GATEWAY_QUEUED", json.readTree(build.payload()).path("status").asText());
        verifyNoInteractions(routes);
        publishQueuedGateway();
        controller.event("b1", "Bearer callback", event);

        var route = ArgumentCaptor.forClass(GatewayRoute.class);
        verify(routes).publishDeployment(route.capture());
        assertEquals("app-demo", route.getValue().id());
        assertEquals("http://demo.staging.svc:80", route.getValue().uri());
        var patch = ArgumentCaptor.forClass(String.class);
        verify(records).patch(eq("apps"), eq("demo"), patch.capture());
        assertEquals(4, json.readTree(patch.getValue()).path("version").intValue());
        JsonNode saved = json.readTree(build.payload());
        assertEquals("PUBLISHED", saved.path("status").asText());
        assertEquals("SUCCESS", saved.at("/cd/status").asText());
        assertEquals(3, saved.path("logs").size());
        assertEquals("build started", saved.at("/logs/0/message").asText());
        assertEquals(event.request(), saved.at("/logs/1/request"));
    }

    @Test
    void frontendPublishesSystemPageRoute() throws Exception {
        assertComponentRoute("frontend", "/report/**", 10, "http://apps.internal/report/");
    }

    @Test
    void backendPublishesHigherPriorityApiRoute() throws Exception {
        assertComponentRoute("backend", "/report/api/**", 5, "http://apps.internal/report/api/");
    }

    @Test
    void deploymentUsesAgentSuppliedPathPrefix() throws Exception {
        assertComponentRoute("frontend", "/analytics-suite/**", 10, "http://apps.internal/analytics-suite/");
    }

    private void assertComponentRoute(String component, String path, int order, String publicUrl) throws Exception {
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(build.payload());
        data.put("appId", "report-" + component).put("systemId", "report")
                .put("component", component).put("gatewayHost", "apps.internal")
                .put("repositoryUrl", "https://gitee.com/team/report-" + component + ".git")
                .put("commit", "a".repeat(40));
        if (path.startsWith("/analytics-suite")) data.put("pathPrefix", "/analytics-suite");
        data.putObject("ci").put("status", "SUCCESS").put("verifiedCommit", "a".repeat(40));
        build = new PlatformRecord("builds", "b1", data.toString());
        when(routes.publishDeployment(any())).thenReturn(1);
        DeployCallback event = json.readValue("""
                {"eventId":"ready","status":"PUBLISHED","stepId":"helm-health","exitCode":0}
                """, DeployCallback.class);
        controller.event("b1", "Bearer callback", event);
        assertEquals("GATEWAY_QUEUED", json.readTree(build.payload()).path("status").asText());
        verifyNoInteractions(routes);
        publishQueuedGateway();
        controller.event("b1", "Bearer callback", event);

        var route = ArgumentCaptor.forClass(GatewayRoute.class);
        verify(routes).publishDeployment(route.capture());
        assertEquals("app-report-" + component, route.getValue().id());
        assertEquals(path, route.getValue().path());
        assertEquals(order, route.getValue().order());
        assertEquals(1, route.getValue().stripPrefix());
        assertEquals("http://report-" + component + ".staging.svc:80", route.getValue().uri());
        JsonNode saved = json.readTree(build.payload());
        assertEquals(publicUrl, saved.path(component + "Url").asText());
        assertEquals("PUBLISHED", saved.path("status").asText());
        var patch = ArgumentCaptor.forClass(String.class);
        verify(records).patch(eq("apps"), eq("report-" + component), patch.capture());
        assertEquals(component, json.readTree(patch.getValue()).path("component").asText());
        assertEquals("report", json.readTree(patch.getValue()).path("systemId").asText());
    }

    @Test
    void failedUpgradeRecordsDiagnosticAndPreservesPublishedRouteAndApp() throws Exception {
        DeployCallback event = json.readValue("""
                {"eventId":"failed","status":"CD_FAILED","stepId":"helm-upgrade","exitCode":1,
                 "message":"timed out","request":{"releaseName":"demo"}}
                """, DeployCallback.class);
        controller.event("b1", "Bearer callback", event);

        JsonNode saved = json.readTree(build.payload());
        assertEquals("CD_FAILED", saved.path("status").asText());
        assertEquals("timed out", saved.path("failure").asText());
        assertEquals(1, saved.at("/logs/1/exitCode").intValue());
        assertEquals(event.request(), saved.at("/logs/1/request"));
        verifyNoInteractions(routes);
        verify(records, never()).patch(anyString(), anyString(), anyString());
    }
}
