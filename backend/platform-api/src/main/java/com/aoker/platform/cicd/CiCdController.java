package com.aoker.platform.cicd;

import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.aoker.platform.gateway.GatewayRoute;
import com.aoker.platform.gateway.GatewayRouteMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/cicd/builds")
public class CiCdController {
    private final PlatformRecordMapper records; private final JenkinsClient jenkins; private final GatewayRouteMapper routes; private final ObjectMapper json;
    private final ApplicationIdentity identity;
    private final String apiToken; private final String callbackToken;
    public CiCdController(PlatformRecordMapper records, JenkinsClient jenkins, GatewayRouteMapper routes, ObjectMapper json, ApplicationIdentity identity,
                          @Value("${platform.ci.api-token:${PLATFORM_TOKEN:}}") String apiToken,
                          @Value("${platform.ci.callback-token:${PLATFORM_CALLBACK_TOKEN:}}") String callbackToken) {
        this.identity=identity; this.records=records; this.jenkins=jenkins; this.routes=routes; this.json=json; this.apiToken=apiToken; this.callbackToken=callbackToken;
    }
    @PostMapping("/{buildId}/ci") @ResponseStatus(HttpStatus.ACCEPTED) @Transactional(noRollbackFor = ResponseStatusException.class)
    public Map<String,Object> trigger(@PathVariable("buildId") String buildId, @RequestHeader(value="Authorization", required=false) String auth,
                                      @Valid @RequestBody CiTriggerRequest request) {
        check(apiToken, auth); ObjectNode build=readBuild(records.lockOne("builds", buildId)); String status=build.path("status").asText();
        validateTrigger(build, request);
        if (!"BUILDING".equals(status) || build.hasNonNull("executorSubmittedAt")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Build cannot be triggered in its current status");
        }
        BuildWorkflowPolicy.verifyReady(build);
        Map<String,String> params=Map.of("GIT_URL",request.gitUrl(),"GIT_BRANCH",request.gitBranch(),"APP_NAME",request.appName(),"IMAGE_TAG",request.imageTag(),"GIT_COMMIT",build.path("commit").asText());
        append(build,"ci-trigger","INFO","Jenkins 请求入参："+params);
        try {
            JenkinsClient.Result result=jenkins.trigger(params);
            build.put("imageTag", request.imageTag()).put("executorSubmittedAt", Instant.now().toString());
            ObjectNode ci=build.with("ci"); ci.put("commit",build.path("commit").asText()); ci.put("status","QUEUED").put("gitUrl",request.gitUrl()).put("gitBranch",request.gitBranch()).put("appName",request.appName()).put("imageTag",request.imageTag());
            if(result.location()!=null) ci.put("queueUrl",result.location());
            if (build.hasNonNull("systemId")) ci.put("systemId", build.path("systemId").asText());
            ci.put("appId", build.path("appId").asText());
            ci.put("responseStatus",result.status()); if(result.body()!=null) ci.put("responseBody",result.body());
            build.put("status","CI_QUEUED"); append(build,"ci-trigger","INFO","Jenkins 响应出参：HTTP "+result.status()+"，Location="+result.location()+"，Body="+result.body());
            save(build); return Map.of("buildId",buildId,"systemId",build.path("systemId").asText(""),"appId",build.path("appId").asText(),"status","CI_QUEUED","queueUrl",result.location()==null?"":result.location());
        } catch (Exception e) { append(build,"ci-trigger","ERROR","Jenkins 调用失败："+e.getMessage()); build.put("status","FAILED").put("failure",e.getMessage()); save(build); throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"Jenkins unavailable",e); }
    }
    @PostMapping("/{buildId}/events") @Transactional
    public void event(@PathVariable("buildId") String buildId,@RequestHeader(value="Authorization",required=false) String auth,@RequestBody DeployCallback event){
        checkCallback(auth); ObjectNode build=readBuild(records.lockOne("builds", buildId)); identity.validateBuild(build); ArrayNode logs=build.withArray("logs");
        if(event.eventId()!=null && logs.findValue("eventId")!=null) for(JsonNode n:logs) if(event.eventId().equals(n.path("eventId").asText())) return;
        if (BuildWorkflowPolicy.managed(build)) validateDeploymentEvent(build, event);
        ObjectNode log=json.createObjectNode().put("eventId",event.eventId()==null? UUID.randomUUID().toString():event.eventId()).put("time",event.timestamp()==null?Instant.now().toString():event.timestamp()).put("level",event.level()==null?"INFO":event.level()).put("stepId",event.stepId()==null?"deploy":event.stepId()).put("message",event.message());
        if(event.exitCode()!=null)log.put("exitCode",event.exitCode()); if(event.durationMs()!=null)log.put("durationMs",event.durationMs()); if(event.request()!=null)log.set("request",event.request()); if(event.response()!=null)log.set("response",json.valueToTree(event.response())); logs.add(log);
        if(event.stepId()!=null && !event.stepId().isBlank()){ObjectNode stage=ensureStep(build,event.stepId(),event.stepId());stage.put("phase","PIPELINE");stage.put("status", "CD_FAILED".equals(event.status())||"FAILED".equals(event.status())?"FAILED":"PUBLISHED".equals(event.status())?"SUCCESS":"RUNNING");stage.put("updatedAt",Instant.now().toString());}
        if(event.status()!=null){String eventStatus=event.status(); if("FAILED".equals(eventStatus)) eventStatus="CD_FAILED"; build.put("status",eventStatus); ObjectNode cd=build.with("cd"); cd.put("status", "PUBLISHED".equals(eventStatus)?"SUCCESS":eventStatus); if("PUBLISHED".equals(eventStatus)) publishDeployment(build); if(eventStatus.endsWith("FAILED"))build.put("failure",event.message());}
        build.put("updatedAt",Instant.now().toString()); save(build);
    }
    private void publishDeployment(ObjectNode build) {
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
        String routePath = "/" + systemId + (backend ? "/api/**" : "/**");
        String host = build.path("gatewayHost").asText(systemId + ".apps.local");
        String uri = "http://" + appId + "." + build.path("namespace").asText("default") + ".svc:80";
        GatewayRoute route = new GatewayRoute(routeId, host, routePath, uri, backend ? 5 : 10,
                true, true, 100, 2, true, "PUBLISHED", build.path("owner").asText("platform"), 1);
        if (routes.publishDeployment(route) == 0) {
            throw new IllegalStateException("Gateway route publication failed");
        }
        String publicUrl = "http://" + host + "/" + systemId + (backend ? "/api/" : "/");
        build.put("routeId", routeId).put("routePath", routePath).put("publicUrl", publicUrl)
                .put("serviceUri", uri);
        ensureStep(build, "gateway-publish", "发布网关路由")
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
                    .put("helmChart", build.path("helmChart").asText("./deploy/helm"))
                    .put("namespace", build.path("namespace").asText("default")).put("gatewayHost", host);
            String deployStep = backend ? "backend-deploy" : "frontend-deploy";
            ensureStep(build, deployStep, backend ? "部署后端应用" : "部署前端应用")
                    .put("status", "SUCCESS").put("completedAt", Instant.now().toString());
        }
        if (records.patch("apps", appId, appPatch.toString()) == 0) {
            throw new IllegalStateException("Registered application is missing");
        }
    }
    private void validateTrigger(ObjectNode build, CiTriggerRequest request) {
        identity.validateBuild(build);
        if ((request.appId() != null && !request.appId().equals(build.path("appId").asText()))
                || (request.systemId() != null && !request.systemId().equals(build.path("systemId").asText()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CI application context differs from build");
        }
        String repository = build.path("repositoryUrl").asText("");
        if (!repository.isBlank() && !ApplicationIdentity.sameRepository(repository, request.gitUrl())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CI repository differs from build");
        }
        String branch = build.path("branch").asText("");
        if (!branch.isBlank() && !branch.equals(request.gitBranch())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CI branch differs from build");
        }
        if (build.hasNonNull("component") && !build.path("appId").asText().equals(request.appName())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Component image name must equal appId");
        }
    }

    @PostMapping("/{buildId}/status")
    @Transactional
    public Map<String, Object> status(@PathVariable("buildId") String buildId,
                                      @RequestHeader(value = "Authorization", required = false) String auth,
                                      @RequestBody Map<String, Object> body) {
        checkCallback(auth);
        ObjectNode stored = readBuild(records.lockOne("builds", buildId));
        ObjectNode build = stored.deepCopy();
        body.forEach((key, value) -> build.set(key, json.valueToTree(value)));
        identity.checkImmutable(stored, build);
        identity.validateBuild(build);
        if (BuildWorkflowPolicy.managed(stored)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Managed pipeline status must use deployment events");
        }
        build.put("updatedAt", Instant.now().toString());
        save(build);
        return Map.of("buildId", buildId, "status", build.path("status").asText());
    }
    private void validateDeploymentEvent(ObjectNode build, DeployCallback event) {
        if (!"SUCCESS".equals(build.path("ci").path("status").asText())
                || !build.path("commit").asText().equals(build.path("ci").path("verifiedCommit").asText())
                || !java.util.Set.of("CD_QUEUED", "CD_RUNNING", "RUNNING", "CD_FAILED").contains(build.path("status").asText())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Deployment requires verified CI and an active deployment");
        }
        if (event.status() != null && !java.util.Set.of("RUNNING", "CD_RUNNING", "FAILED", "CD_FAILED", "PUBLISHED").contains(event.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported deployment status");
        }
        if ("PUBLISHED".equals(event.status()) && (!"helm-health".equals(event.stepId()) || event.exitCode() == null || event.exitCode() != 0)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Publication requires a successful deployment health check");
        }
    }

    private void checkCallback(String auth) {
        if (callbackToken != null && callbackToken.equals(apiToken)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Configure a distinct PLATFORM_CALLBACK_TOKEN");
        }
        check(callbackToken, auth);
    }

    private ObjectNode readBuild(PlatformRecord r){if(r==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Build not found");try{return (ObjectNode)json.readTree(r.payload());}catch(Exception e){throw new IllegalStateException(e);}}
    void save(ObjectNode b){records.upsert(new PlatformRecord("builds",b.path("id").asText(),b.toString()));}
    ObjectNode ensureStep(ObjectNode b,String id,String title){for(JsonNode n:b.withArray("progress"))if(id.equals(n.path("id").asText()))return (ObjectNode)n;ObjectNode n=json.createObjectNode().put("id",id).put("title",title).put("phase","PIPELINE").put("status","TODO");b.withArray("progress").add(n);return n;}
    void append(ObjectNode b,String step,String level,String msg){b.withArray("logs").addObject().put("time",Instant.now().toString()).put("level",level).put("stepId",step).put("message",msg);}
    static void check(String token,String auth){if(token==null||token.isBlank()||!("Bearer "+token).equals(auth))throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid token");}
}
