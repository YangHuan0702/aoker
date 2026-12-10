package com.aoker.platform.executor;

import com.aoker.platform.gateway.GatewayRoute;
import com.aoker.platform.gateway.GatewayRouteMapper;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/executor/jobs")
public class ExecutorJobController {
    private final ExecutorClient executor;
    private final PlatformRecordMapper records;
    private final GatewayRouteMapper routes;
    private final ObjectMapper json;
    private final String callbackUrl;
    private final String callbackToken;
    private final String publicBaseUrl;

    public ExecutorJobController(ExecutorClient executor, PlatformRecordMapper records,
                                 GatewayRouteMapper routes, ObjectMapper json,
                                 @Value("${platform.executor.callback-url:http://localhost:8080/api/executor/jobs}") String callbackUrl,
                                 @Value("${platform.executor.token:}") String callbackToken,
                                 @Value("${platform.gateway.public-base-url:http://localhost:8081}") String publicBaseUrl) {
        this.executor = executor;
        this.records = records;
        this.routes = routes;
        this.json = json;
        this.callbackUrl = callbackUrl.replaceAll("/$", "");
        this.callbackToken = callbackToken;
        this.publicBaseUrl = publicBaseUrl.replaceAll("/$", "");
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> create(@RequestHeader(value = "Authorization", required = false) String authorization,
                                     @Valid @RequestBody ExecutorJob request) {
        checkCallbackToken(authorization);
        validateRepository(request.repositoryUrl());
        if (!request.appId().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid appId");
        if (request.gatewayHost() != null && !request.gatewayHost().matches("[A-Za-z0-9.-]{1,253}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid gatewayHost");
        if (request.effectiveGatewayPath().contains("..") || !request.effectiveGatewayPath().startsWith("/")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "gatewayPath must start with / and cannot contain ..");
        if (request.buildId() != null && !request.buildId().isBlank() && !request.buildId().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid buildId");
        if (request.branch() != null && !request.branch().matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,199}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid branch");
        if (request.commit() != null && !request.commit().matches("[A-Fa-f0-9]{7,64}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "commit must be a Git SHA");
        String buildId = request.buildId() == null || request.buildId().isBlank()
                ? "build-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : request.buildId();
        if (records.findOne("builds", buildId) != null) throw new ResponseStatusException(HttpStatus.CONFLICT, "buildId already exists");
        ObjectNode build = initialBuild(buildId, request);
        records.upsert(new PlatformRecord("builds", buildId, build.toString()));
        try {
            executor.submit(new ExecutorSubmission(buildId, request.appId(), request.appName(), request.repositoryUrl(),
                    request.effectiveBranch(), request.commit(), request.effectiveProjectPath(), request.effectiveDockerfile(),
                    request.imageName(), request.effectiveContainerPort(), request.hostPort(), request.effectiveHealthPath(),
                    request.gatewayHost(), request.effectiveGatewayPath(), request.effectiveOwner(), request.environment(), callbackUrl));
        } catch (Exception e) {
            updateStatus(buildId, new ExecutorStatus("FAILED", null, null, null, "无法提交 Executor：" + rootMessage(e), null));
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Executor unavailable", e);
        }
        return Map.of("buildId", buildId, "appId", request.appId(), "status", "BUILDING");
    }

    @PostMapping("/{buildId}/events")
    public void event(@PathVariable String buildId, @RequestHeader(value = "Authorization", required = false) String authorization,
                      @RequestBody ExecutorEvent event) {
        checkCallbackToken(authorization);
        PlatformRecord record = requireBuild(buildId);
        ObjectNode build = object(record.payload());
        ArrayNode logs = build.withArray("logs");
        ObjectNode log = json.createObjectNode().put("time", event.timestamp() == null ? Instant.now().toString() : event.timestamp())
                .put("level", event.level() == null ? "INFO" : event.level()).put("message", event.message());
        if (event.stepId() != null && !event.stepId().isBlank()) log.put("stepId", event.stepId());
        logs.add(log);
        while (logs.size() > 3000) logs.remove(0);
        if (event.stepId() != null && !event.stepId().isBlank()) updateStep(build, event.stepId(), event);
        build.put("updatedAt", Instant.now().toString());
        records.upsert(new PlatformRecord("builds", buildId, build.toString()));
    }

    @PostMapping("/{buildId}/status")
    public Map<String, Object> status(@PathVariable String buildId, @RequestHeader(value = "Authorization", required = false) String authorization,
                                      @RequestBody ExecutorStatus status) {
        checkCallbackToken(authorization);
        updateStatus(buildId, status);
        return Map.of("buildId", buildId, "status", status.status());
    }

    private void updateStatus(String buildId, ExecutorStatus status) {
        PlatformRecord record = requireBuild(buildId);
        ObjectNode build = object(record.payload());
        String normalized = status.status() == null ? "FAILED" : status.status().toUpperCase();
        if (!java.util.Set.of("RUNNING", "SUCCESS", "FAILED").contains(normalized)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid executor status");
        build.put("status", normalized);
        build.put("updatedAt", Instant.now().toString());
        if (status.image() != null) build.put("image", status.image());
        if (status.containerName() != null) build.put("containerName", status.containerName());
        if (status.serviceUri() != null) build.put("serviceUri", status.serviceUri());
        if (status.hostPort() != null) build.put("hostPort", status.hostPort());
        if ("FAILED".equals(normalized)) {
            build.put("failure", status.error() == null ? "Executor failed" : status.error());
            build.put("failedStage", "部署");
        }
        ObjectNode deploymentStep = findOrCreateStep(build, "backend-deploy", "部署应用", "PIPELINE");
        deploymentStep.put("status", "SUCCESS".equals(normalized) ? "SUCCESS" : "FAILED".equals(normalized) ? "FAILED" : "RUNNING");
        deploymentStep.put("updatedAt", Instant.now().toString());
        if ("SUCCESS".equals(normalized)) {
            try { publishRoute(build, status); }
            catch (Exception e) {
                build.put("status", "FAILED").put("failure", "网关路由发布失败：" + rootMessage(e)).put("failedStage", "网关路由");
                build.withArray("logs").addObject().put("time", Instant.now().toString()).put("level", "ERROR")
                        .put("stepId", "gateway-publish").put("message", "网关路由发布失败：" + rootMessage(e));
                findOrCreateStep(build, "gateway-publish", "发布网关路由", "PIPELINE").put("status", "FAILED");
            }
        }
        if ("FAILED".equals(build.path("status").asText())) findOrCreateStep(build, "backend-deploy", "部署应用", "PIPELINE").put("status", "FAILED");
        records.upsert(new PlatformRecord("builds", buildId, build.toString()));
    }

    private void publishRoute(ObjectNode build, ExecutorStatus status) {
        String appId = build.path("appId").asText();
        String host = build.path("gatewayHost").asText();
        String path = build.path("gatewayPath").asText("/");
        String uri = status.serviceUri();
        if (host.isBlank() || uri == null || uri.isBlank()) {
            build.put("status", "FAILED").put("failure", "Executor 未返回 gatewayHost 或 serviceUri").put("failedStage", "网关路由");
            findOrCreateStep(build, "gateway-publish", "发布网关路由", "PIPELINE").put("status", "FAILED");
            return;
        }
        String routeId = "app-" + appId;
        String normalizedPath = path.equals("/") ? "/**" : (path.endsWith("/") ? path.substring(0, path.length() - 1) : path) + "/**";
        GatewayRoute route = new GatewayRoute(routeId, host, normalizedPath, uri,
                0, true, true, 100, 2, true, "DRAFT", build.path("owner").asText("executor"), 0);
        routes.save(route);
        if (routes.publishOne(routeId) == 0) throw new IllegalStateException("gateway route could not be published");
        build.put("routeId", routeId).put("routePath", route.path()).put("publicUrl", publicBaseUrl + path);
        build.put("status", "PUBLISHED");
        ObjectNode step = findOrCreateStep(build, "gateway-publish", "发布网关路由", "PIPELINE");
        step.put("status", "SUCCESS").put("completedAt", Instant.now().toString());
        build.withArray("logs").addObject().put("time", Instant.now().toString()).put("level", "INFO")
                .put("stepId", "gateway-publish").put("message", "网关路由已发布：" + publicBaseUrl + path);
    }

    private ObjectNode initialBuild(String id, ExecutorJob request) {
        ObjectNode b = json.createObjectNode().put("id", id).put("appId", request.appId())
                .put("appName", request.appName() == null ? request.appId() : request.appName())
                .put("repositoryUrl", request.repositoryUrl()).put("branch", request.effectiveBranch())
                .put("owner", request.effectiveOwner()).put("status", "BUILDING")
                .put("startedAt", Instant.now().toString()).put("updatedAt", Instant.now().toString())
                .put("gatewayHost", request.gatewayHost() == null ? request.appId() + ".apps.local" : request.gatewayHost())
                .put("gatewayPath", request.effectiveGatewayPath());
        ArrayNode progress = b.putArray("progress");
        progress.add(step("backend-deploy", "部署应用", "PIPELINE", "RUNNING"));
        progress.add(step("gateway-publish", "发布网关路由", "PIPELINE", "TODO"));
        b.putArray("logs").addObject().put("time", Instant.now().toString()).put("level", "INFO")
                .put("stepId", "backend-deploy").put("message", "已提交 Docker Executor，等待执行");
        return b;
    }

    private ObjectNode step(String id, String title, String phase, String status) {
        return json.createObjectNode().put("id", id).put("title", title).put("phase", phase).put("status", status);
    }

    private void updateStep(ObjectNode build, String id, ExecutorEvent event) {
        ObjectNode step = findOrCreateStep(build, id, id, "PIPELINE");
        String level = event.level() == null ? "INFO" : event.level();
        if ("ERROR".equalsIgnoreCase(level)) step.put("status", "FAILED");
        else if ("SUCCESS".equalsIgnoreCase(level)) step.put("status", "SUCCESS");
        else step.put("status", "RUNNING");
        step.put("updatedAt", event.timestamp() == null ? Instant.now().toString() : event.timestamp());
    }

    private ObjectNode findOrCreateStep(ObjectNode build, String id, String title, String phase) {
        ArrayNode progress = build.withArray("progress");
        for (JsonNode item : progress) if (id.equals(item.path("id").asText())) return (ObjectNode) item;
        ObjectNode step = step(id, title, phase, "TODO"); progress.add(step); return step;
    }

    private PlatformRecord requireBuild(String id) {
        PlatformRecord record = records.findOne("builds", id);
        if (record == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Build not found");
        return record;
    }

    private ObjectNode object(String payload) { try { return (ObjectNode) json.readTree(payload); } catch (Exception e) { throw new IllegalStateException(e); } }
    private void validateRepository(String url) {
        if (url == null || !url.matches("https://(www\\.)?gitee\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:\\.git)?(?:/.*)?"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "repositoryUrl must be an HTTPS Gitee repository");
    }
    private void checkCallbackToken(String authorization) {
        if (!callbackToken.isBlank() && !("Bearer " + callbackToken).equals(authorization))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid executor token");
    }
    private String rootMessage(Exception e) { return e.getCause() == null || e.getCause().getMessage() == null ? e.getMessage() : e.getCause().getMessage(); }
}
