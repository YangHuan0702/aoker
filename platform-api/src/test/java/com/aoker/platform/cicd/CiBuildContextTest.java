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
    private final CiCdController controller = new CiCdController(records, jenkins, json, identity, "api");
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
        assertEquals("backend", saved.at("/ci/projectType").asText());
        assertEquals("CI_QUEUED", saved.path("status").asText());
        verify(jenkins).trigger(Map.of("GIT_URL", REPOSITORY, "GIT_BRANCH", "main", "APP_NAME", "report-backend", "IMAGE_TAG", "v1", "GIT_COMMIT", "a".repeat(40), "PROJECT_TYPE", "backend"));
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
        for (String response : List.of("{\"building\":false,\"result\":\"SUCCESS\",\"actions\":[{\"parameters\":[{\"name\":\"PROJECT_TYPE\",\"value\":\"backend\"}]}]}",
                "{\"building\":false,\"result\":\"SUCCESS\",\"actions\":[{\"lastBuiltRevision\":{\"SHA1\":\"" + "b".repeat(40) + "\"}},{\"parameters\":[{\"name\":\"PROJECT_TYPE\",\"value\":\"backend\"}]}]}")) {
            ObjectNode data = (ObjectNode) json.readTree(build.payload());
            data.put("status", "CI_RUNNING");
            data.putObject("ci").put("buildUrl", "http://jenkins/job/1/").put("imageTag", "v1");
            build = new PlatformRecord("builds", "b1", data.toString());
            when(records.findAll("builds")).thenReturn(List.of(build));
            when(jenkins.get(anyString())).thenReturn(new JenkinsClient.Result(200, null, response));
            CdParameters cdParameters = new CdParameters("124.222.172.18:80", "library", "default", 1, 80, 8080, 0);
            new CiCdPoller(records, jenkins, cdParameters, json, identity, mock(GatewayPublisher.class), mock(org.springframework.transaction.PlatformTransactionManager.class)).poll();
            assertEquals("CI_FAILED", json.readTree(build.payload()).path("status").asText());
            verify(jenkins, never()).triggerCd(anyMap());
        }
    }

    @Test
    void missingOrWrongJenkinsProjectTypePreventsDeployment() throws Exception {
        ObjectNode original = (ObjectNode) json.readTree(build.payload());
        for (String actualType : List.of("", "frontend")) {
            ObjectNode data = original.deepCopy();
            data.put("status", "CI_RUNNING");
            data.putObject("ci").put("buildUrl", "http://jenkins/job/1/").put("imageTag", "v1");
            build = new PlatformRecord("builds", "b1", data.toString());
            when(records.findAll("builds")).thenReturn(List.of(build));
            ObjectNode response = json.createObjectNode().put("building", false).put("result", "SUCCESS");
            var actions = response.putArray("actions");
            actions.addObject().putObject("lastBuiltRevision").put("SHA1", "a".repeat(40));
            if (!actualType.isBlank()) actions.addObject().putArray("parameters").addObject()
                    .put("name", "PROJECT_TYPE").put("value", actualType);
            when(jenkins.get(anyString())).thenReturn(new JenkinsClient.Result(200, null, response.toString()));
            var parameters = new CdParameters("124.222.172.18:80", "library", "default", 1, 80, 8080, 0);
            new CiCdPoller(records, jenkins, parameters, json, identity, mock(GatewayPublisher.class),
                    mock(org.springframework.transaction.PlatformTransactionManager.class)).poll();
            var saved = json.readTree(build.payload());
            assertEquals("CI_FAILED", saved.path("status").asText());
            assertTrue(saved.path("failure").asText().contains("PROJECT_TYPE="));
            verify(jenkins, never()).triggerCd(anyMap());
        }
    }

    @Test
    void pollingUsesLockedCurrentStateAndPreservesPublishedResult() throws Exception {
        ObjectNode queued = (ObjectNode) json.readTree(build.payload());
        queued.put("status", "CI_RUNNING");
        queued.putObject("ci").put("buildUrl", "http://jenkins/job/1/");
        PlatformRecord snapshot = new PlatformRecord("builds", "b1", queued.toString());
        ObjectNode published = queued.deepCopy();
        published.put("status", "PUBLISHED");
        published.putArray("logs").addObject().put("message", "publication completed");
        build = new PlatformRecord("builds", "b1", published.toString());
        when(records.findAll("builds")).thenReturn(List.of(snapshot));
        CdParameters cdParameters = new CdParameters("124.222.172.18:80", "library", "default", 1, 80, 8080, 0);

        new CiCdPoller(records, jenkins, cdParameters, json, identity, mock(GatewayPublisher.class),
                mock(org.springframework.transaction.PlatformTransactionManager.class)).poll();

        verify(records).lockOne("builds", "b1");
        verify(records, never()).upsert(any());
        verifyNoInteractions(jenkins);
        assertEquals("PUBLISHED", json.readTree(build.payload()).path("status").asText());
        assertEquals("publication completed", json.readTree(build.payload()).at("/logs/0/message").asText());
    }

    @Test
    void cdRequestUsesRegisteredAppAndVerifiedImage() throws Exception {
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(build.payload());
        data.put("status", "CI_RUNNING").put("namespace", "apps");
        data.putObject("ci").put("buildUrl", "http://jenkins/job/1/").put("imageTag", "backend-v1");
        build = new PlatformRecord("builds", "b1", data.toString());
        when(records.findAll("builds")).thenReturn(List.of(build));
        when(jenkins.get(anyString())).thenReturn(new JenkinsClient.Result(200, null, "{\"building\":false,\"result\":\"SUCCESS\",\"actions\":[{\"lastBuiltRevision\":{\"SHA1\":\"" + "a".repeat(40) + "\"}},{\"parameters\":[{\"name\":\"PROJECT_TYPE\",\"value\":\"backend\"}]}]}"));
        CdParameters cdParameters = new CdParameters("124.222.172.18:80", "library", "default", 1, 80, 8080, 0);
        when(jenkins.triggerCd(anyMap())).thenReturn(new JenkinsClient.Result(201, "http://jenkins/queue/cd/", "queued"));
        var poller = new CiCdPoller(records, jenkins, cdParameters, json, identity, mock(GatewayPublisher.class), mock(org.springframework.transaction.PlatformTransactionManager.class));
        poller.poll();
        assertEquals("CD_QUEUED", json.readTree(build.payload()).path("status").asText());
        poller.poll();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> payload = ArgumentCaptor.forClass(Map.class);
        verify(jenkins).triggerCd(payload.capture());
        assertEquals(Map.of("APP_NAME", "report-backend", "IMAGE_TAG", "backend-v1", "HARBOR_HOST", "124.222.172.18:80",
                "HARBOR_PROJECT", "library", "NAMESPACE", "apps", "REPLICAS", "1", "CONTAINER_PORT", "8080"), payload.getValue());
        assertEquals("CD_QUEUED", json.readTree(build.payload()).path("status").asText());
    }
}
