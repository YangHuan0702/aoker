package com.aoker.platform.cicd;

import com.aoker.platform.gateway.GatewayRoute;
import com.aoker.platform.gateway.GatewayRouteMapper;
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
            routes, json, "api", "callback");
    private PlatformRecord build = new PlatformRecord("builds", "b1", """
            {"id":"b1","appId":"demo","version":4,"namespace":"staging","status":"CD_RUNNING",
             "logs":[{"message":"build started"}]}
            """);

    @BeforeEach
    void persistBuildUpdates() {
        when(records.lockOne("builds", "b1")).thenAnswer(call -> build);
        when(records.upsert(any(PlatformRecord.class))).thenAnswer(call -> {
            build = call.getArgument(0);
            return 1;
        });
    }

    @Test
    void successfulHealthCheckPublishesRouteAndVersionOnceOnReplay() throws Exception {
        when(routes.publishDeployment(any())).thenReturn(1);
        DeployCallback event = json.readValue("""
                {"eventId":"ready","status":"PUBLISHED","stepId":"helm-health","exitCode":0,
                 "request":["helm","status","demo"],"response":{"exitCode":0,"output":"ready"}}
                """, DeployCallback.class);
        controller.event("b1", "Bearer callback", event);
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
        assertEquals(2, saved.path("logs").size());
        assertEquals("build started", saved.at("/logs/0/message").asText());
        assertEquals(event.request(), saved.at("/logs/1/request"));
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
