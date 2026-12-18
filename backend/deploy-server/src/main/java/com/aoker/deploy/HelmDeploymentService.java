package com.aoker.deploy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.http.MediaType;
import java.io.*;import java.time.*;import java.util.*;import java.util.concurrent.*;

@Service
public class HelmDeploymentService {
 private final RestClient http; private final String token; private final String helm; private final ObjectMapper json; private final boolean createNamespace;
 public HelmDeploymentService(RestClient.Builder b,ObjectMapper j,@Value("${deploy.platform-token:${PLATFORM_CALLBACK_TOKEN:}}")String t,@Value("${deploy.helm-binary:helm}")String h,@Value("${deploy.create-namespace:true}")boolean cn){http=b.build();json=j;token=t;helm=h;createNamespace=cn;}
 public void deploy(DeployRequest r){CompletableFuture.runAsync(()->run(r,false));}
 public void rollback(DeployRequest r){CompletableFuture.runAsync(()->run(r,true));}
 private void run(DeployRequest r,boolean rollback){long start=System.currentTimeMillis();String step=rollback?"helm-rollback":"helm-upgrade";Map<String,Object> req=Map.of("systemId",r.systemId()==null?"":r.systemId(),"appId",r.appId(),"buildId",r.buildId(),"releaseName",r.releaseName(),"namespace",r.namespace(),"chart",r.chart(),"imageTag",r.imageTag());
  emit(r,new DeployEvent(UUID.randomUUID().toString(),"INFO",step,"Helm 请求入参："+req,"RUNNING",Instant.now().toString(),null,null,req,null,r.attemptId()));
  try{List<String> cmd=new ArrayList<>(rollback?List.of(helm,"rollback",r.releaseName(),"--namespace",r.namespace(),"--wait","--timeout","5m"):List.of(helm,"upgrade","--install",r.releaseName(),r.chart(),"--namespace",r.namespace(),"--wait","--timeout","5m","--set","image.tag="+r.imageTag()));if(!rollback&&createNamespace)cmd.add("--create-namespace");
   Process p=new ProcessBuilder(cmd).redirectErrorStream(true).start();String out=read(p.getInputStream());int code=p.waitFor();long ms=System.currentTimeMillis()-start;Map<String,Object> response=Map.of("exitCode",code,"output",out);
   emit(r,new DeployEvent(UUID.randomUUID().toString(),code==0?"INFO":"ERROR",step,"Helm 命令出参："+response,code==0?"CD_RUNNING":"CD_FAILED",Instant.now().toString(),code,ms,req,response,r.attemptId())); if(code!=0)return;
   List<String> status=List.of(helm,"status",r.releaseName(),"--namespace",r.namespace(),"--output","json");Process hp=new ProcessBuilder(status).redirectErrorStream(true).start();String hs=read(hp.getInputStream());int hc=hp.waitFor();Map<String,Object> health=Map.of("exitCode",hc,"output",hs);String finalStatus=hc==0?"PUBLISHED":"CD_FAILED";emit(r,new DeployEvent(UUID.randomUUID().toString(),hc==0?"INFO":"ERROR","helm-health",hc==0?"Helm 发布健康检查通过":"Helm 发布健康检查失败",finalStatus,Instant.now().toString(),hc,System.currentTimeMillis()-start,status,health,r.attemptId()));
  }catch(Exception e){emit(r,new DeployEvent(UUID.randomUUID().toString(),"ERROR",step,"deploy-server 执行异常："+e.getMessage(),"CD_FAILED",Instant.now().toString(),-1,System.currentTimeMillis()-start,req,null,r.attemptId()));}
 }
 private String read(InputStream in)throws IOException{return new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);}
 private void emit(DeployRequest r,DeployEvent e){if(r.callbackUrl()==null||r.callbackUrl().isBlank())return;var q=http.post().uri(r.callbackUrl()).contentType(MediaType.APPLICATION_JSON).body(e);if(!token.isBlank())q.header("Authorization","Bearer "+token);try{q.retrieve().toBodilessEntity();}catch(Exception ignored){System.err.println("deploy callback failed: "+ignored.getMessage());}}
}
