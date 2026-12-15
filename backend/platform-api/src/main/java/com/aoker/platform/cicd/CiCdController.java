package com.aoker.platform.cicd;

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
    private final String apiToken; private final String callbackToken;
    public CiCdController(PlatformRecordMapper records, JenkinsClient jenkins, GatewayRouteMapper routes, ObjectMapper json,
                          @Value("${platform.ci.api-token:${PLATFORM_TOKEN:}}") String apiToken,
                          @Value("${platform.ci.callback-token:${PLATFORM_TOKEN:}}") String callbackToken) {
        this.records=records; this.jenkins=jenkins; this.routes=routes; this.json=json; this.apiToken=apiToken; this.callbackToken=callbackToken;
    }
    @PostMapping("/{buildId}/ci") @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String,Object> trigger(@PathVariable("buildId") String buildId, @RequestHeader(value="Authorization", required=false) String auth,
                                      @Valid @RequestBody CiTriggerRequest request) {
        check(apiToken, auth); ObjectNode build=load(buildId); String status=build.path("status").asText();
        if ("PUBLISHED".equals(status) || "FAILED".equals(status)) throw new ResponseStatusException(HttpStatus.CONFLICT,"build is terminal");
        Map<String,String> params=Map.of("GIT_URL",request.gitUrl(),"GIT_BRANCH",request.gitBranch(),"APP_NAME",request.appName(),"IMAGE_TAG",request.imageTag());
        append(build,"ci-trigger","INFO","Jenkins 请求入参："+params);
        try {
            JenkinsClient.Result result=jenkins.trigger(params);
            ObjectNode ci=build.with("ci"); ci.put("status","QUEUED").put("gitUrl",request.gitUrl()).put("gitBranch",request.gitBranch()).put("appName",request.appName()).put("imageTag",request.imageTag());
            if(result.location()!=null) ci.put("queueUrl",result.location());
            ci.put("responseStatus",result.status()); if(result.body()!=null) ci.put("responseBody",result.body());
            build.put("status","CI_QUEUED"); append(build,"ci-trigger","INFO","Jenkins 响应出参：HTTP "+result.status()+"，Location="+result.location()+"，Body="+result.body());
            save(build); return Map.of("buildId",buildId,"status","CI_QUEUED","queueUrl",result.location()==null?"":result.location());
        } catch (Exception e) { append(build,"ci-trigger","ERROR","Jenkins 调用失败："+e.getMessage()); build.put("status","FAILED").put("failure",e.getMessage()); save(build); throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"Jenkins unavailable",e); }
    }
    @PostMapping("/{buildId}/events") @Transactional
    public void event(@PathVariable("buildId") String buildId,@RequestHeader(value="Authorization",required=false) String auth,@RequestBody DeployCallback event){
        check(callbackToken,auth); ObjectNode build=readBuild(records.lockOne("builds", buildId)); ArrayNode logs=build.withArray("logs");
        if(event.eventId()!=null && logs.findValue("eventId")!=null) for(JsonNode n:logs) if(event.eventId().equals(n.path("eventId").asText())) return;
        ObjectNode log=json.createObjectNode().put("eventId",event.eventId()==null? UUID.randomUUID().toString():event.eventId()).put("time",event.timestamp()==null?Instant.now().toString():event.timestamp()).put("level",event.level()==null?"INFO":event.level()).put("stepId",event.stepId()==null?"deploy":event.stepId()).put("message",event.message());
        if(event.exitCode()!=null)log.put("exitCode",event.exitCode()); if(event.durationMs()!=null)log.put("durationMs",event.durationMs()); if(event.request()!=null)log.set("request",event.request()); if(event.response()!=null)log.set("response",json.valueToTree(event.response())); logs.add(log);
        if(event.stepId()!=null && !event.stepId().isBlank()){ObjectNode stage=ensureStep(build,event.stepId(),event.stepId());stage.put("phase","PIPELINE");stage.put("status", "CD_FAILED".equals(event.status())||"FAILED".equals(event.status())?"FAILED":"PUBLISHED".equals(event.status())?"SUCCESS":"RUNNING");stage.put("updatedAt",Instant.now().toString());}
        if(event.status()!=null){String eventStatus=event.status(); if("FAILED".equals(eventStatus)) eventStatus="CD_FAILED"; build.put("status",eventStatus); ObjectNode cd=build.with("cd"); cd.put("status", "PUBLISHED".equals(eventStatus)?"SUCCESS":eventStatus); if("PUBLISHED".equals(eventStatus)){ObjectNode gateway=ensureStep(build,"gateway-publish","发布网关路由"); String appId=build.path("appId").asText(); String routeId="app-"+appId; String uri="http://"+appId+"."+build.path("namespace").asText("default")+".svc:80"; GatewayRoute route=new GatewayRoute(routeId,build.path("gatewayHost").asText(appId+".apps.local"),"/"+appId+"/**",uri,10,true,true,100,2,true,"PUBLISHED",build.path("owner").asText("platform"),1); if(routes.publishDeployment(route)==0)throw new IllegalStateException("Gateway route publication failed"); gateway.put("status","SUCCESS").put("completedAt",Instant.now().toString()); String publicUrl="http://"+build.path("gatewayHost").asText(appId+".apps.local")+"/"+appId+"/"; build.put("routeId",routeId).put("routePath","/"+appId+"/**").put("publicUrl",publicUrl); ObjectNode appPatch=json.createObjectNode().put("status","PUBLISHED").put("url",publicUrl).put("publicUrl",publicUrl).put("repositoryUrl",build.path("repositoryUrl").asText()).put("branch",build.path("branch").asText()).put("commit",build.path("commit").asText()).put("version",build.path("version").asInt(1)); records.patch("apps",appId,appPatch.toString());} if(eventStatus.endsWith("FAILED"))build.put("failure",event.message());}
        build.put("updatedAt",Instant.now().toString()); save(build);
    }
    @PostMapping("/{buildId}/status") public Map<String,Object> status(@PathVariable("buildId") String buildId,@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Map<String,Object> body){check(callbackToken,auth);ObjectNode b=load(buildId);body.forEach((k,v)->b.set(k,json.valueToTree(v)));b.put("updatedAt",Instant.now().toString());save(b);return Map.of("buildId",buildId,"status",b.path("status").asText());}
    ObjectNode load(String id){return readBuild(records.findOne("builds",id));}
    private ObjectNode readBuild(PlatformRecord r){if(r==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Build not found");try{return (ObjectNode)json.readTree(r.payload());}catch(Exception e){throw new IllegalStateException(e);}}
    void save(ObjectNode b){records.upsert(new PlatformRecord("builds",b.path("id").asText(),b.toString()));}
    ObjectNode ensureStep(ObjectNode b,String id,String title){for(JsonNode n:b.withArray("progress"))if(id.equals(n.path("id").asText()))return (ObjectNode)n;ObjectNode n=json.createObjectNode().put("id",id).put("title",title).put("phase","PIPELINE").put("status","TODO");b.withArray("progress").add(n);return n;}
    void append(ObjectNode b,String step,String level,String msg){b.withArray("logs").addObject().put("time",Instant.now().toString()).put("level",level).put("stepId",step).put("message",msg);}
    static void check(String token,String auth){if(token==null||token.isBlank()||!("Bearer "+token).equals(auth))throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid token");}
}
