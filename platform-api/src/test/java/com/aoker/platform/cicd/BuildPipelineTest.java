package com.aoker.platform.cicd;

import com.aoker.platform.gateway.GatewayRouteMapper;
import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BuildPipelineTest {
    private static final String COMMIT = "a".repeat(40);
    private static final String REPOSITORY = "https://gitee.com/team/report-frontend.git";
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformRecordMapper records = mock(PlatformRecordMapper.class);
    private final JenkinsClient jenkins = mock(JenkinsClient.class);
    private final DeployServerClient deploy = mock(DeployServerClient.class);
    private final GatewayRouteMapper routes = mock(GatewayRouteMapper.class);
    private final ApplicationIdentity identity = new ApplicationIdentity(records, json);
    private final CiCdController controller = new CiCdController(records, jenkins, json, identity, "agent", "callback");
    private final BuildRetryController retries = new BuildRetryController(records, json, identity);
    private final GatewayPublisher publisher = new GatewayPublisher(records, routes, json, identity);
    private final CiCdPoller poller = new CiCdPoller(records, jenkins, deploy, json, identity, publisher,
            mock(PlatformTransactionManager.class));
    private PlatformRecord stored;

    @BeforeEach
    void setup() throws Exception {
        ObjectNode build = (ObjectNode) json.readTree("""
                {"id":"b1","appId":"report-frontend","systemId":"report","component":"frontend",
                 "status":"BUILDING","branch":"main","version":2,
                 "repositoryUrl":"https://gitee.com/team/report-frontend.git"}
                """);
        BuildWorkflowPolicy.initialize(build);
        for (JsonNode step : build.path("progress")) {
            if (step.path("phase").asText().equals("AI")) ((ObjectNode) step).put("status", "SUCCESS");
        }
        build.putArray("todos").addObject().put("id", "page").put("status", "DONE");
        build.putObject("checksEvidence").put("commit", COMMIT).put("exitCode", 0).put("cleanWorktree", true)
                .put("completedAt", "2026-12-17T00:00:00Z").putArray("command").add("npm").add("run").add("build");
        persist(build);
        when(records.findAll("builds")).thenAnswer(call -> List.of(stored));
        when(records.lockOne("builds", "b1")).thenAnswer(call -> stored);
        when(records.upsert(any())).thenAnswer(call -> { stored = call.getArgument(0); return 1; });
        when(records.findOne("apps", "report-frontend")).thenReturn(new PlatformRecord("apps", "report-frontend", """
                {"id":"report-frontend","systemId":"report","component":"frontend",
                 "repositoryUrl":"https://gitee.com/team/report-frontend.git","version":1,"status":"PUBLISHED"}
                """));
        when(records.patch(eq("apps"), eq("report-frontend"), anyString())).thenReturn(1);
        when(routes.publishDeployment(any())).thenReturn(1);
        when(jenkins.trigger(anyMap())).thenReturn(new JenkinsClient.Result(201, "http://jenkins/queue/1/", "queued"));
        when(deploy.deploy(anyMap())).thenReturn(new DeployServerClient.Result(202, "accepted"));
    }

    private ObjectNode build() throws Exception {
        return (ObjectNode) json.readTree(stored.payload());
    }

    private void persist(ObjectNode build) {
        stored = new PlatformRecord("builds", "b1", build.toString());
    }

    private BuildPushRequest push(String commit) {
        return new BuildPushRequest(commit, "main", REPOSITORY, "v2", "report", "report-frontend", "git push succeeded");
    }

    private void healthyCi(ObjectNode build) {
        build.put("commit", COMMIT).put("imageTag", "v2").put("pipelineSubmittedAt", "accepted");
        build.putObject("ci").put("status", "SUCCESS").put("verifiedCommit", COMMIT).put("imageTag", "v2");
    }

    @Test
    void pushCompletesLocalPhaseAndQueuesPipelineOnlyOnce() throws Exception {
        ObjectNode pending = build();
        PipelineSupport.step(pending, "gitee-push", "push").put("status", "TODO");
        persist(pending);
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        assertEquals("CI_PENDING", build().path("status").asText());
        assertEquals("SUCCESS", PipelineSupport.step(build(), "gitee-push", "push").path("status").asText());
        String submittedAt = build().path("pipelineSubmittedAt").asText();
        assertFalse(submittedAt.isBlank());
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        assertEquals(submittedAt, build().path("pipelineSubmittedAt").asText());
        verify(records, times(1)).upsert(any());
        verifyNoInteractions(jenkins, deploy, routes);
        assertThrows(ResponseStatusException.class, () -> controller.pushed("b1", "Bearer agent", push("b".repeat(40))));
    }

    @Test
    void pushRejectsIncompletePlanAndWrongOwnership() throws Exception {
        ObjectNode pending = build();
        ((ObjectNode) pending.withArray("todos").get(0)).put("status", "OPEN");
        persist(pending);
        assertThrows(ResponseStatusException.class, () -> controller.pushed("b1", "Bearer agent", push(COMMIT)));
        assertThrows(ResponseStatusException.class, () -> controller.pushed("b1", "Bearer agent",
                new BuildPushRequest(COMMIT, "main", REPOSITORY, "v2", "other", "report-frontend", "push")));
        verify(records, never()).upsert(any());
        verifyNoInteractions(jenkins, deploy);
    }

    @Test
    void platformRunsEveryStageAfterOnePushReport() throws Exception {
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        poller.poll();
        assertEquals("CI_QUEUED", build().path("status").asText());
        when(jenkins.get(contains("queue"))).thenReturn(new JenkinsClient.Result(200, null,
                "{\"executable\":{\"url\":\"http://jenkins/job/2/\",\"number\":2}}"));
        when(jenkins.get(contains("job"))).thenReturn(new JenkinsClient.Result(200, null,
                "{\"building\":false,\"result\":\"SUCCESS\",\"actions\":[{\"lastBuiltRevision\":{\"SHA1\":\"" + COMMIT + "\"}}]}"));
        poller.poll();
        assertEquals("CI_RUNNING", build().path("status").asText());
        poller.poll();
        assertEquals("CD_QUEUED", build().path("status").asText());
        poller.poll();
        assertEquals("CD_RUNNING", build().path("status").asText());
        String attempt = build().at("/cd/attemptId").asText();
        controller.event("b1", "Bearer callback", json.readValue("""
                {"eventId":"health","status":"PUBLISHED","stepId":"helm-health","exitCode":0,"attemptId":"%s"}
                """.formatted(attempt), DeployCallback.class));
        assertEquals("GATEWAY_QUEUED", build().path("status").asText());
        verifyNoInteractions(routes);
        poller.poll();
        assertEquals("PUBLISHED", build().path("status").asText());
        verify(jenkins, times(1)).trigger(anyMap());
        verify(deploy, times(1)).deploy(anyMap());
        verify(routes, times(1)).publishDeployment(any());
    }

    @Test
    void ciRetryKeepsBuildAndCommitAndDiscardsOldQueue() throws Exception {
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        ObjectNode failed = build();
        failed.put("status", "CI_FAILED").put("failure", "compile failed");
        failed.with("ci").put("status", "FAILED").put("queueUrl", "old-queue").put("buildUrl", "old-build");
        persist(failed);
        retries.retry("b1");
        assertEquals("CI_PENDING", build().path("status").asText());
        assertEquals(COMMIT, build().path("commit").asText());
        assertEquals("v2", build().path("imageTag").asText());
        assertFalse(build().path("ci").has("queueUrl"));
        assertEquals("old-build", build().at("/pipelineAttempts/0/ci/buildUrl").asText());
        assertThrows(ResponseStatusException.class, () -> retries.retry("b1"));
        poller.poll();
        verify(jenkins).trigger(argThat(parameters -> COMMIT.equals(parameters.get("GIT_COMMIT")) && "v2".equals(parameters.get("IMAGE_TAG"))));
    }

    @Test
    void cdRetryReusesImageAndRejectsCallbacksFromOldAttempt() throws Exception {
        ObjectNode failed = build();
        healthyCi(failed);
        failed.put("status", "CD_FAILED");
        failed.putObject("cd").put("status", "FAILED").put("attemptId", "old-attempt");
        persist(failed);
        retries.retry("b1");
        assertEquals("CD_QUEUED", build().path("status").asText());
        String newAttempt = build().at("/cd/attemptId").asText();
        assertNotEquals("old-attempt", newAttempt);
        DeployCallback stale = json.readValue("""
                {"eventId":"old","status":"PUBLISHED","stepId":"helm-health","exitCode":0,"attemptId":"old-attempt"}
                """, DeployCallback.class);
        assertThrows(ResponseStatusException.class, () -> controller.event("b1", "Bearer callback", stale));
        poller.poll();
        verifyNoInteractions(jenkins);
        verify(deploy).deploy(argThat(payload -> "v2".equals(((java.util.Map<?, ?>) payload).get("imageTag"))
                && newAttempt.equals(((java.util.Map<?, ?>) payload).get("attemptId"))));
    }

    @Test
    void failedGatewayIsPersistedAndRetriesWithoutCiOrCd() throws Exception {
        ObjectNode queued = build();
        healthyCi(queued);
        queued.put("status", "GATEWAY_QUEUED");
        queued.putObject("cd").put("status", "SUCCESS");
        persist(queued);
        when(routes.publishDeployment(any())).thenThrow(new IllegalStateException("route unavailable"));
        poller.poll();
        assertEquals("GATEWAY_FAILED", build().path("status").asText());
        assertEquals("SUCCESS", build().at("/cd/status").asText());
        retries.retry("b1");
        doReturn(1).when(routes).publishDeployment(any());
        poller.poll();
        assertEquals("PUBLISHED", build().path("status").asText());
        assertEquals("GATEWAY", build().at("/pipelineAttempts/0/stage").asText());
        verifyNoInteractions(jenkins, deploy);
        verify(records, times(1)).patch(eq("apps"), eq("report-frontend"), anyString());
    }

    @Test
    void retryRejectsLocalFailuresRunningAndPublishedBuilds() throws Exception {
        ObjectNode original = build();
        for (String status : List.of("FAILED", "BUILDING", "CI_PENDING", "CI_RUNNING", "CD_RUNNING", "GATEWAY_QUEUED", "PUBLISHED")) {
            ObjectNode candidate = original.deepCopy();
            candidate.put("status", status);
            persist(candidate);
            assertThrows(ResponseStatusException.class, () -> retries.retry("b1"), status);
        }
        verify(records, never()).upsert(any());
    }

    @Test
    void retiredDockerBuildCannotBeRetriedThroughJenkins() throws Exception {
        ObjectNode retired = build();
        retired.put("status", "FAILED").put("pipelineSubmittedAt", "accepted");
        persist(retired);
        assertThrows(ResponseStatusException.class, () -> retries.retry("b1"));
        verify(records, never()).upsert(any());
        verifyNoInteractions(jenkins, deploy, routes);
    }

    @Test
    void legacyFailedCdCanResumeWithVerifiedCi() throws Exception {
        ObjectNode failed = build();
        failed.remove("workflowPolicyVersion");
        failed.remove("checksEvidence");
        failed.remove("todos");
        healthyCi(failed);
        failed.put("status", "FAILED");
        failed.putObject("cd").put("status", "FAILED");
        persist(failed);
        retries.retry("b1");
        assertEquals("CD_QUEUED", build().path("status").asText());
        assertEquals(COMMIT, build().path("commit").asText());
    }
}
