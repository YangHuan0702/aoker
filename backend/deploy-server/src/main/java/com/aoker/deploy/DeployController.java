package com.aoker.deploy;
import jakarta.validation.Valid;import org.springframework.beans.factory.annotation.Value;import org.springframework.http.*;import org.springframework.web.bind.annotation.*;import org.springframework.web.server.ResponseStatusException;import java.util.*;
@RestController @RequestMapping("/api/deployments") public class DeployController {
 private final HelmDeploymentService service; private final String token;
 public DeployController(HelmDeploymentService s,@Value("${deploy.api-token:${DEPLOY_SERVER_TOKEN:}}")String t){service=s;token=t;}
 @PostMapping @ResponseStatus(HttpStatus.ACCEPTED) public Map<String,Object> deploy(@RequestHeader(value="Authorization",required=false)String a,@Valid @RequestBody DeployRequest r){check(a);service.deploy(r);return Map.of("buildId",r.buildId(),"status","CD_RUNNING");}
 @PostMapping("/{buildId}/rollback") @ResponseStatus(HttpStatus.ACCEPTED) public Map<String,Object> rollback(@RequestHeader(value="Authorization",required=false)String a,@PathVariable String buildId,@Valid @RequestBody DeployRequest r){check(a);if(!buildId.equals(r.buildId()))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"buildId mismatch");service.rollback(r);return Map.of("buildId",buildId,"status","ROLLBACK_RUNNING");}
 private void check(String a){if(token==null||token.isBlank()||!("Bearer "+token).equals(a))throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid token");}
}
