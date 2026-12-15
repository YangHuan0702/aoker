package com.aoker.platform.cicd;

import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;

@Component
public class CiCdPoller {
    private final PlatformRecordMapper records; private final JenkinsClient jenkins; private final DeployServerClient deploy; private final ObjectMapper json;
    public CiCdPoller(PlatformRecordMapper records,JenkinsClient jenkins,DeployServerClient deploy,ObjectMapper json){this.records=records;this.jenkins=jenkins;this.deploy=deploy;this.json=json;}
    @Scheduled(fixedDelayString="${platform.ci.poll-ms:10000}")
    public void poll(){
        for(PlatformRecord row:records.findAll("builds")){
            try{ObjectNode b=(ObjectNode)json.readTree(row.payload());String status=b.path("status").asText();
                if("CI_QUEUED".equals(status)||"CI_RUNNING".equals(status)) pollCi(b);
                else if("CD_FAILED".equals(status) && b.path("retryCount").asInt(0) < 3) { b.put("retryCount", b.path("retryCount").asInt(0)+1); append(b,"retry","WARN","CD 失败，按当前状态自动重试第 "+b.path("retryCount").asInt()+" 次"); triggerDeploy(b); }
            }catch(Exception e){try{ObjectNode failed=(ObjectNode)json.readTree(row.payload());append(failed,"ci-status","ERROR","CI/CD 状态轮询异常："+e.getMessage());save(failed);}catch(Exception ignored){System.err.println("CI/CD poll failed: "+e.getMessage());}}
        }
    }
    private void pollCi(ObjectNode b){
        ObjectNode ci=b.with("ci"); String queue=ci.path("queueUrl").asText(""); String buildUrl=ci.path("buildUrl").asText("");
        JenkinsClient.Result result; String pollUrl;
        if(!buildUrl.isBlank()) pollUrl=buildUrl+(buildUrl.endsWith("/")?"":"/")+"api/json"; else if(!queue.isBlank()) pollUrl=queue+(queue.endsWith("/")?"":"/")+"api/json"; else return;
        append(b,"ci-status","INFO","Jenkins 状态查询入参：GET "+pollUrl);
        try { result=jenkins.get(pollUrl); } catch(Exception e) { append(b,"ci-status","ERROR","Jenkins 状态查询异常："+e.getMessage());save(b);return; }
        append(b,"ci-status","INFO","Jenkins 状态查询出参：HTTP "+result.status()+"，Location="+result.location()+"，Body="+result.body());
        try { JsonNode n=result.body()==null?json.nullNode():json.readTree(result.body());
            if(buildUrl.isBlank() && n.has("executable")){ci.put("buildUrl",n.path("executable").path("url").asText());ci.put("buildNumber",n.path("executable").path("number").asInt());b.put("status","CI_RUNNING");save(b);return;}
            if(n.path("building").asBoolean(true)) {b.put("status","CI_RUNNING");save(b);return;}
            String resultName=n.path("result").asText(""); if("SUCCESS".equals(resultName)){ci.put("status","SUCCESS");b.put("status","CD_QUEUED");append(b,"ci","INFO","CI 构建成功，开始调用 deploy-server"); triggerDeploy(b);} else if(!resultName.isBlank()){ci.put("status","FAILED");b.put("status","FAILED").put("failure","Jenkins CI 结果："+resultName);append(b,"ci","ERROR","CI 失败："+resultName);save(b);}
        }catch(Exception e){append(b,"ci-status","ERROR","解析 Jenkins 出参失败："+e.getMessage());save(b);}
    }
    private void triggerDeploy(ObjectNode b){
        b.put("status","CD_QUEUED"); save(b);
        Map<String,Object> payload=Map.of("buildId",b.path("id").asText(),"appId",b.path("appId").asText(),"releaseName",b.path("appId").asText(),"namespace",b.path("namespace").asText("default"),"chart",b.path("helmChart").asText("./deploy/helm"),"imageTag",b.path("ci").path("imageTag").asText(),"callbackUrl",System.getenv().getOrDefault("PLATFORM_CALLBACK_BASE_URL","http://localhost:8080")+"/api/cicd/builds/"+b.path("id").asText()+"/events");
        append(b,"cd-trigger","INFO","deploy-server 请求入参："+payload);
        try{DeployServerClient.Result r=deploy.deploy(payload);append(b,"cd-trigger","INFO","deploy-server 响应出参：HTTP "+r.status()+"，Body="+r.body());b.put("status","CD_RUNNING");b.with("cd").put("status","RUNNING").put("responseStatus",r.status()).put("responseBody",r.body());save(b);}catch(Exception e){b.put("status","FAILED").put("failure",e.getMessage());append(b,"cd-trigger","ERROR","deploy-server 调用失败："+e.getMessage());save(b);}
    }
    private void save(ObjectNode b){records.upsert(new PlatformRecord("builds",b.path("id").asText(),b.toString()));}
    private void append(ObjectNode b,String step,String level,String msg){b.withArray("logs").addObject().put("time",Instant.now().toString()).put("level",level).put("stepId",step).put("message",msg);b.put("updatedAt",Instant.now().toString());}
}
