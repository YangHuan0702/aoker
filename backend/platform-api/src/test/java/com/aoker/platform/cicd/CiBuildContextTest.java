package com.aoker.platform.cicd;

import com.aoker.platform.gateway.GatewayRouteMapper;
import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CiBuildContextTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformRecordMapper records = mock(PlatformRecordMapper.class);
    private final JenkinsClient jenkins = mock(JenkinsClient.class);
    private final GatewayRouteMapper routes = mock(GatewayRouteMapper.class);
    private final ApplicationIdentity identity = new ApplicationIdentity(records, json);
    private final CiCdController controller = new CiCdController(records, jenkins, json, identity, "api", "callback");
    private static final String REPOSITORY = "https://gitee.com/team/report-backend.git";
    private PlatformRecord build;

    @BeforeEach
    void setup() throws Exception {
        build = new PlatformRecord("builds", "b1", """
                {"id":"b1","systemId":"report","appId":"report-backend","component":"backend",
                 "status":"BUILDING","repositoryUrl":"https://gitee.com/team/report-backend.git","branch":"main"}
                """);
        ObjectNode data = (ObjectNode) json.readTree(build.payload());
        BuildWorkflowPolicy.initialize(data);
        data.put("commit", "a".repeat(40));
        for (var stage : data.path("progress")) {
            if (stage.path("phase").asText().equals("AI")) ((ObjectNode) stage).put("status", "SUCCESS");
        }
        data.putArray("todos").addObject().put("id", "feature").put("status", "DONE");
        data.putObject("checksEvidence").put("commit", "a".repeat(40)).put("exitCode", 0)
                .put("cleanWorktree", true).put("completedAt", "2026-12-17T00:00:00Z")
                .putArray("command").add("npm").add("test");
        build = new PlatformRecord("builds", "b1", data.toString());
        when(records.lockOne("builds", "b1")).thenAnswer(call -> build);
        when(records.findOne("apps", "report-backend")).thenReturn(new PlatformRecord("apps", "report-backend", """
                {"id":"report-backend","systemId":"report","component":"backend",
                 "repositoryUrl":"https://gitee.com/team/report-backend.git"}
                """));
        when(records.upsert(any())).thenAnswer(call -> { build = call.getArgument(0); return 1; });
        when(jenkins.trigger(anyMap())).thenReturn(new JenkinsClient.Result(201, "http://jenkins/queue/1/", "queued"));
    }

    @Test
    void ciPersistsCanonicalContextAndRejectsDuplicateTrigger() throws Exception {
        CiTriggerRequest request = new CiTriggerRequest(REPOSITORY, "main", "report-backend", "v1", "report", "report-backend");
        controller.trigger("b1", "Bearer api", request);
        var saved = json.readTree(build.payload());
        assertEquals("report", saved.at("/ci/systemId").asText());
        assertEquals("report-backend", saved.at("/ci/appId").asText());
        assertEquals("CI_QUEUED", saved.path("status").asText());
        verify(jenkins).trigger(Map.of("GIT_URL", REPOSITORY, "GIT_BRANCH", "main", "APP_NAME", "report-backend", "IMAGE_TAG", "v1", "GIT_COMMIT", "a".repeat(40)));
        assertThrows(ResponseStatusException.class, () -> controller.trigger("b1", "Bearer api", request));
        verifyNoMoreInteractions(jenkins);
    }

    @Test
    void ciRejectsCrossSystemApplicationRepositoryAndImageName() {
        for (CiTriggerRequest request : List.of(
                new CiTriggerRequest(REPOSITORY, "main", "report-backend", "v1", "other", "report-backend"),
                new CiTriggerRequest(REPOSITORY, "main", "report-backend", "v1", "report", "report-frontend"),
                new CiTriggerRequest("https://gitee.com/team/report-frontend.git", "main", "report-backend", "v1", "report", "report-backend"),
                new CiTriggerRequest(REPOSITORY, "main", "report-frontend", "v1", "report", "report-backend"),
                new CiTriggerRequest(REPOSITORY, "other", "report-backend", "v1", "report", "report-backend"))) {
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> controller.trigger("b1", "Bearer api", request)).getStatusCode());
        }
        verifyNoInteractions(jenkins);
        verify(records, never()).upsert(any());
    }

    @Test
    void statusCallbackProtectsOwnership() {
        for (String field : List.of("id", "systemId", "appId", "component", "repositoryUrl")) {
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> controller.status("b1", "Bearer callback", Map.of(field, "other"))).getStatusCode());
        }
        verify(records, never()).upsert(any());
    }

    @Test
    void deploymentCallbackRejectsCorruptBuildOwnership() throws Exception {
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(build.payload());
        data.put("systemId", "other");
        build = new PlatformRecord("builds", "b1", data.toString());
        DeployCallback event = json.readValue("{\"eventId\":\"ready\",\"status\":\"PUBLISHED\"}", DeployCallback.class);
        assertThrows(ResponseStatusException.class, () -> controller.event("b1", "Bearer callback", event));
        verifyNoInteractions(routes);
        verify(records, never()).upsert(any());
    }

    @Test
    void ciReadinessIsEnforcedEvenWhenCallingTriggerDirectly() throws Exception {
        var original = json.readTree(build.payload());
        for (String missing : List.of("progress", "todos", "commit", "checksEvidence")) {
            ObjectNode data = ((ObjectNode) original).deepCopy();
            data.remove(missing);
            build = new PlatformRecord("builds", "b1", data.toString());
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> controller.trigger("b1", "Bearer api", new CiTriggerRequest(REPOSITORY, "main", "report-backend", "v1", "report", "report-backend"))).getStatusCode());
        }
        verifyNoInteractions(jenkins);
    }

    @Test
    void missingOrDifferentJenkinsCommitPreventsDeployment() throws Exception {
        for (String response : List.of("{\"building\":false,\"result\":\"SUCCESS\"}",
                "{\"building\":false,\"result\":\"SUCCESS\",\"actions\":[{\"lastBuiltRevision\":{\"SHA1\":\"" + "b".repeat(40) + "\"}}]}")) {
            ObjectNode data = (ObjectNode) json.readTree(build.payload());
            data.put("status", "CI_RUNNING");
            data.putObject("ci").put("buildUrl", "http://jenkins/job/1/").put("imageTag", "v1");
            build = new PlatformRecord("builds", "b1", data.toString());
            when(records.findAll("builds")).thenReturn(List.of(build));
            when(jenkins.get(anyString())).thenReturn(new JenkinsClient.Result(200, null, response));
            DeployServerClient deploy = mock(DeployServerClient.class);
            new CiCdPoller(records, jenkins, deploy, json, identity, mock(GatewayPublisher.class), mock(org.springframework.transaction.PlatformTransactionManager.class)).poll();
            assertEquals("CI_FAILED", json.readTree(build.payload()).path("status").asText());
            verifyNoInteractions(deploy);
        }
    }

    @Test
    void genericStatusCannotPublishManagedBuild() {
        assertThrows(ResponseStatusException.class,
                () -> controller.status("b1", "Bearer callback", Map.of("status", "PUBLISHED")));
        verifyNoInteractions(routes);
        verify(records, never()).upsert(any());
    }

    @Test
    void agentTokenCannotSendDeploymentEvents() throws Exception {
        DeployCallback event = json.readValue("{\"status\":\"PUBLISHED\",\"stepId\":\"helm-health\",\"exitCode\":0}", DeployCallback.class);
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException.class,
                () -> controller.event("b1", "Bearer api", event)).getStatusCode());
        var misconfigured = new CiCdController(records, jenkins, json, identity, "same", "same");
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                () -> misconfigured.event("b1", "Bearer same", event)).getStatusCode());
    }

    @Test
    void pollingUsesLockedCurrentStateAndPreservesPublishedCallback() throws Exception {
        ObjectNode queued = (ObjectNode) json.readTree(build.payload());
        queued.put("status", "CI_RUNNING");
        queued.putObject("ci").put("buildUrl", "http://jenkins/job/1/");
        PlatformRecord snapshot = new PlatformRecord("builds", "b1", queued.toString());
        ObjectNode published = queued.deepCopy();
        published.put("status", "PUBLISHED");
        published.putArray("logs").addObject().put("message", "publication callback completed");
        build = new PlatformRecord("builds", "b1", published.toString());
        when(records.findAll("builds")).thenReturn(List.of(snapshot));
        DeployServerClient deploy = mock(DeployServerClient.class);

        new CiCdPoller(records, jenkins, deploy, json, identity, mock(GatewayPublisher.class),
                mock(org.springframework.transaction.PlatformTransactionManager.class)).poll();

        verify(records).lockOne("builds", "b1");
        verify(records, never()).upsert(any());
        verifyNoInteractions(jenkins, deploy);
        assertEquals("PUBLISHED", json.readTree(build.payload()).path("status").asText());
        assertEquals("publication callback completed", json.readTree(build.payload()).at("/logs/0/message").asText());
    }

    @Test
    void publicationRequiresVerifiedCiAndSuccessfulHealthEvent() throws Exception {
        ObjectNode active = (ObjectNode) json.readTree(build.payload());
        active.put("status", "CD_RUNNING");
        active.putObject("ci").put("status", "SUCCESS").put("verifiedCommit", "a".repeat(40));
        for (String eventJson : List.of(
                "{\"status\":\"PUBLISHED\",\"stepId\":\"helm-upgrade\",\"exitCode\":0}",
                "{\"status\":\"PUBLISHED\",\"stepId\":\"helm-health\",\"exitCode\":1}",
                "{\"status\":\"PUBLISHED\",\"stepId\":\"helm-health\"}")) {
            build = new PlatformRecord("builds", "b1", active.toString());
            DeployCallback event = json.readValue(eventJson, DeployCallback.class);
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> controller.event("b1", "Bearer callback", event)).getStatusCode());
        }
        active.with("ci").put("verifiedCommit", "b".repeat(40));
        build = new PlatformRecord("builds", "b1", active.toString());
        DeployCallback validHealth = json.readValue(
                "{\"status\":\"PUBLISHED\",\"stepId\":\"helm-health\",\"exitCode\":0}", DeployCallback.class);
        assertThrows(ResponseStatusException.class, () -> controller.event("b1", "Bearer callback", validHealth));
        verifyNoInteractions(routes);
        verify(records, never()).upsert(any());
    }

    @Test
    void deployRequestCarriesSystemAndAppFromBuild() throws Exception {
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(build.payload());
        data.put("status", "CI_RUNNING").put("helmChart", "/charts/report-backend").put("namespace", "apps");
        data.putObject("ci").put("buildUrl", "http://jenkins/job/1/").put("imageTag", "backend-v1");
        build = new PlatformRecord("builds", "b1", data.toString());
        when(records.findAll("builds")).thenReturn(List.of(build));
        when(jenkins.get(anyString())).thenReturn(new JenkinsClient.Result(200, null, "{\"building\":false,\"result\":\"SUCCESS\",\"actions\":[{\"lastBuiltRevision\":{\"SHA1\":\"" + "a".repeat(40) + "\"}}]}"));
        DeployServerClient deploy = mock(DeployServerClient.class);
        when(deploy.deploy(anyMap())).thenReturn(new DeployServerClient.Result(202, "accepted"));
        new CiCdPoller(records, jenkins, deploy, json, identity, mock(GatewayPublisher.class), mock(org.springframework.transaction.PlatformTransactionManager.class)).poll();
        assertEquals("CD_QUEUED", json.readTree(build.payload()).path("status").asText());
        new CiCdPoller(records, jenkins, deploy, json, identity, mock(GatewayPublisher.class), mock(org.springframework.transaction.PlatformTransactionManager.class)).poll();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(deploy).deploy(payload.capture());
        assertEquals("report", payload.getValue().get("systemId"));
        assertEquals("report-backend", payload.getValue().get("appId"));
        assertEquals("report-backend", payload.getValue().get("releaseName"));
        assertEquals("backend-v1", payload.getValue().get("imageTag"));
        assertEquals("/charts/report-backend", payload.getValue().get("chart"));
        assertEquals("apps", payload.getValue().get("namespace"));
        assertEquals("CD_RUNNING", json.readTree(build.payload()).path("status").asText());
    }
}
