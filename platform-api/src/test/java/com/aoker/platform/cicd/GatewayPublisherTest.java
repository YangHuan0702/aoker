package com.aoker.platform.cicd;

import com.aoker.platform.gateway.GatewayRoute;
import com.aoker.platform.gateway.GatewayRouteMapper;
import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GatewayPublisherTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformRecordMapper records = mock(PlatformRecordMapper.class);
    private final GatewayRouteMapper routes = mock(GatewayRouteMapper.class);
    private final GatewayPublisher publisher = new GatewayPublisher(records, routes, json, new ApplicationIdentity(records, json));

    private ObjectNode build(String component) {
        ObjectNode build = json.createObjectNode().put("id", "b1").put("appId", "report-" + component)
                .put("systemId", "report").put("component", component).put("gatewayHost", "apps.internal")
                .put("namespace", "apps").put("status", "GATEWAY_QUEUED").put("version", 4).put("commit", "a".repeat(40))
                .put("repositoryUrl", "https://gitee.com/team/report-" + component + ".git");
        build.putObject("ci").put("status", "SUCCESS").put("verifiedCommit", "a".repeat(40));
        build.putObject("cd").put("status", "SUCCESS");
        when(records.findOne("apps", "report-" + component)).thenReturn(new PlatformRecord("apps", "report-" + component,
                json.createObjectNode().put("id", "report-" + component).put("systemId", "report")
                        .put("component", component).put("repositoryUrl", build.path("repositoryUrl").asText()).toString()));
        when(routes.publishDeployment(any())).thenReturn(1);
        when(records.patch(eq("apps"), anyString(), anyString())).thenReturn(1);
        return build;
    }

    @Test
    void frontendUsesPageRouteAndConfiguredServicePort() {
        ObjectNode build = build("frontend").put("servicePort", 8088);
        publisher.publish(build);
        ArgumentCaptor<GatewayRoute> route = ArgumentCaptor.forClass(GatewayRoute.class);
        verify(routes).publishDeployment(route.capture());
        assertEquals("/report/**", route.getValue().path());
        assertEquals(10, route.getValue().order());
        assertEquals("http://report-frontend.apps.svc:8088", route.getValue().uri());
        assertEquals("http://apps.internal/report/", build.path("frontendUrl").asText());
        assertEquals("PUBLISHED", build.path("status").asText());
    }

    @Test
    void backendUsesApiRouteWithHigherPriorityAndBackendPort() throws Exception {
        ObjectNode build = build("backend").put("servicePort", 8080).put("containerPort", 8080);
        publisher.publish(build);
        ArgumentCaptor<GatewayRoute> route = ArgumentCaptor.forClass(GatewayRoute.class);
        verify(routes).publishDeployment(route.capture());
        assertEquals("/report/api/**", route.getValue().path());
        assertEquals(5, route.getValue().order());
        assertEquals(1, route.getValue().stripPrefix());
        assertEquals("http://report-backend.apps.svc:8080", route.getValue().uri());
        ArgumentCaptor<String> patch = ArgumentCaptor.forClass(String.class);
        verify(records).patch(eq("apps"), eq("report-backend"), patch.capture());
        assertEquals(4, json.readTree(patch.getValue()).path("version").asInt());
        assertEquals(8080, json.readTree(patch.getValue()).path("servicePort").asInt());
    }

    @Test
    void customPathPrefixAndLegacyPortRemainSupported() {
        ObjectNode build = build("frontend").put("pathPrefix", "/analytics-suite");
        publisher.publish(build);
        ArgumentCaptor<GatewayRoute> route = ArgumentCaptor.forClass(GatewayRoute.class);
        verify(routes).publishDeployment(route.capture());
        assertEquals("/analytics-suite/**", route.getValue().path());
        assertEquals("http://report-frontend.apps.svc:80", route.getValue().uri());
    }

    @Test
    void failedOrUnverifiedPipelineCannotPublish() {
        ObjectNode build = build("backend");
        build.with("cd").put("status", "FAILED");
        assertThrows(IllegalStateException.class, () -> publisher.publish(build));
        build.with("cd").put("status", "SUCCESS");
        build.with("ci").put("verifiedCommit", "b".repeat(40));
        assertThrows(IllegalStateException.class, () -> publisher.publish(build));
        verifyNoInteractions(routes);
        verify(records, never()).patch(anyString(), anyString(), anyString());
    }
}
