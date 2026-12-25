package com.aoker.platform.cicd;

import com.aoker.platform.gateway.GatewayRoute;
import com.aoker.platform.gateway.GatewayRouteMapper;
import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
public class GatewayPublisher {
    private final PlatformRecordMapper records;
    private final GatewayRouteMapper routes;
    private final ObjectMapper json;
    private final ApplicationIdentity identity;

    public GatewayPublisher(PlatformRecordMapper records, GatewayRouteMapper routes,
                            ObjectMapper json, ApplicationIdentity identity) {
        this.records = records;
        this.routes = routes;
        this.json = json;
        this.identity = identity;
    }

    public void publish(ObjectNode build) {
        if (!PipelineSupport.verifiedCi(build) || !"SUCCESS".equals(build.path("cd").path("status").asText())) {
            throw new IllegalStateException("Gateway publication requires verified CI and healthy CD");
        }
        String appId = build.path("appId").asText();
        String component = build.path("component").asText();
        boolean separated = "frontend".equals(component) || "backend".equals(component);
        String systemId = separated ? build.path("systemId").asText() : appId;
        if (separated && (systemId.isBlank() || !appId.equals(systemId + "-" + component))) {
            throw new IllegalStateException("Invalid component application identity");
        }
        if (separated) {
            records.lockSystem(systemId);
            identity.validateBuild(build);
        }
        boolean backend = "backend".equals(component);
        String routeId = "app-" + appId;
        String pathPrefix = build.path("pathPrefix").asText("/" + systemId);
        if (!pathPrefix.matches("/[a-z0-9](?:[a-z0-9/-]*[a-z0-9])?")
                || pathPrefix.contains("//") || pathPrefix.contains("..")) {
            throw new IllegalStateException("Invalid gateway pathPrefix");
        }
        String routePath = pathPrefix + (backend ? "/api/**" : "/**");
        String host = build.path("gatewayHost").asText(systemId + ".apps.local");
        String uri = "http://" + appId + "." + build.path("namespace").asText("default") + ".svc:" + build.path("servicePort").asInt(80);
        GatewayRoute route = new GatewayRoute(routeId, host, routePath, uri, backend ? 5 : 10,
                true, true, 100, 2, true, "PUBLISHED", build.path("owner").asText("platform"), 1,
                build.path("tenantId").asText("default"));
        if (routes.publishDeployment(route) == 0) {
            throw new IllegalStateException("Gateway route publication failed");
        }
        String publicUrl = "http://" + host + pathPrefix + (backend ? "/api/" : "/");
        build.put("routeId", routeId).put("routePath", routePath).put("publicUrl", publicUrl)
                .put("serviceUri", uri);
        PipelineSupport.step(build, "gateway-publish", "发布网关路由")
                .put("status", "SUCCESS").put("completedAt", Instant.now().toString());
        ObjectNode appPatch = json.createObjectNode().put("status", "PUBLISHED")
                .put("url", publicUrl).put("publicUrl", publicUrl).put("routeId", routeId)
                .put("serviceUri", uri).put("repositoryUrl", build.path("repositoryUrl").asText())
                .put("branch", build.path("branch").asText()).put("commit", build.path("commit").asText())
                .put("version", build.path("version").asInt(1));
        if (separated) {
            String addressField = backend ? "backendUrl" : "frontendUrl";
            build.put(addressField, publicUrl);
            appPatch.put(addressField, publicUrl).put("systemId", systemId).put("component", component)
                    .put("namespace", build.path("namespace").asText("default")).put("gatewayHost", host)
                    .put("containerPort", build.path("containerPort").asInt(backend ? 8080 : 80))
                    .put("servicePort", build.path("servicePort").asInt(80));
            String deployStep = backend ? "backend-deploy" : "frontend-deploy";
            PipelineSupport.step(build, deployStep, backend ? "部署后端应用" : "部署前端应用")
                    .put("status", "SUCCESS").put("completedAt", Instant.now().toString());
        }
        if (records.patch("apps", appId, appPatch.toString()) == 0) {
            throw new IllegalStateException("Registered application is missing");
        }
        build.put("status", "PUBLISHED").put("completedAt", Instant.now().toString());
        build.remove("failure");
        build.remove("failedStage");
        PipelineSupport.log(build, "gateway-publish", "INFO", "网关发布完成，构建已完成");
    }
}
