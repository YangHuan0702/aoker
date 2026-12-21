package com.aoker.platform.cicd;

import com.aoker.platform.gateway.GatewayRouteMapper;
import com.aoker.platform.records.ApplicationIdentity;
import com.aoker.platform.records.BuildWorkflowPolicy;
import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordController;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BuildPipelineTest {
    private static final String COMMIT = "a".repeat(40);
    private static final String REPOSITORY = "https://gitee.com/team/report-frontend.git";
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformRecordMapper records = mock(PlatformRecordMapper.class);
    private final JenkinsClient jenkins = mock(JenkinsClient.class);
    private final CdParameters cdParameters = new CdParameters("124.222.172.18:80", "library", "default", 1, 80, 8080, 0);
    private final GatewayRouteMapper routes = mock(GatewayRouteMapper.class);
    private final ApplicationIdentity identity = new ApplicationIdentity(records, json);
    private final CiCdController controller = new CiCdController(records, jenkins, json, identity, "agent");
    private final BuildRetryController retries = new BuildRetryController(records, json, identity);
    private final GatewayPublisher publisher = new GatewayPublisher(records, routes, json, identity);
    private final CiCdPoller poller = new CiCdPoller(records, jenkins, cdParameters, json, identity, publisher,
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
        when(jenkins.triggerCd(anyMap())).thenReturn(new JenkinsClient.Result(201, "http://jenkins/queue/cd/", "queued"));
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

    private String cdResult(String result) throws Exception {
        ObjectNode response = json.createObjectNode().put("building", false).put("result", result);
        var parameters = response.putArray("actions").addObject().putArray("parameters");
        CdParameters.parameters(build()).forEach((key, value) -> parameters.addObject().put("name", key).put("value", value));
        return response.toString();
    }

    private void finishCd() throws Exception {
        doReturn(new JenkinsClient.Result(200, null,
                "{\"executable\":{\"url\":\"http://jenkins/job/common-cd/3/\",\"number\":3}}")).when(jenkins).get("http://jenkins/queue/cd/api/json");
        poller.poll();
        assertEquals("CD_RUNNING", build().path("status").asText());
        when(jenkins.get("http://jenkins/job/common-cd/3/api/json")).thenReturn(new JenkinsClient.Result(200, null, cdResult("SUCCESS")));
        poller.poll();
    }

    @Test
    void pushCompletesLocalPhaseAndQueuesPipelineOnlyOnce() throws Exception {
        ObjectNode pending = build();
        PipelineSupport.step(pending, "gitee-push", "push").put("status", "TODO");
        persist(pending);
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        assertEquals("CI_PENDING", build().path("status").asText());
        assertEquals("frontend", build().at("/ci/projectType").asText());
        assertEquals("SUCCESS", PipelineSupport.step(build(), "gitee-push", "push").path("status").asText());
        String submittedAt = build().path("pipelineSubmittedAt").asText();
        assertFalse(submittedAt.isBlank());
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        assertEquals(submittedAt, build().path("pipelineSubmittedAt").asText());
        verify(records, times(1)).upsert(any());
        verifyNoInteractions(jenkins, routes);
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
        verifyNoInteractions(jenkins);
    }

    @Test
    void platformRunsEveryStageAfterOnePushReport() throws Exception {
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        poller.poll();
        assertEquals("CI_QUEUED", build().path("status").asText());
        verify(jenkins).trigger(argThat(parameters -> "frontend".equals(parameters.get("PROJECT_TYPE"))));
        when(jenkins.get(contains("queue"))).thenReturn(new JenkinsClient.Result(200, null,
                "{\"executable\":{\"url\":\"http://jenkins/job/2/\",\"number\":2}}"));
        when(jenkins.get(contains("job"))).thenReturn(new JenkinsClient.Result(200, null,
                "{\"building\":false,\"result\":\"SUCCESS\",\"actions\":[{\"lastBuiltRevision\":{\"SHA1\":\"" + COMMIT + "\"}},{\"parameters\":[{\"name\":\"PROJECT_TYPE\",\"value\":\"frontend\"}]}]}"));
        poller.poll();
        assertEquals("CI_RUNNING", build().path("status").asText());
        poller.poll();
        assertEquals("CD_QUEUED", build().path("status").asText());
        poller.poll();
        assertEquals("QUEUED", build().at("/cd/status").asText());
        finishCd();
        assertEquals("GATEWAY_QUEUED", build().path("status").asText());
        verifyNoInteractions(routes);
        poller.poll();
        assertEquals("PUBLISHED", build().path("status").asText());
        verify(jenkins, times(1)).trigger(anyMap());
        verify(jenkins, times(1)).triggerCd(anyMap());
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
        verify(jenkins).trigger(argThat(parameters -> COMMIT.equals(parameters.get("GIT_COMMIT")) && "v2".equals(parameters.get("IMAGE_TAG"))
                && "frontend".equals(parameters.get("PROJECT_TYPE"))));
    }

    @Test
    void cdRetryReusesImageAndDiscardsOldQueue() throws Exception {
        ObjectNode failed = build();
        healthyCi(failed);
        failed.put("status", "CD_FAILED");
        failed.putObject("cd").put("status", "FAILED").put("attemptId", "old-attempt");
        persist(failed);
        retries.retry("b1");
        assertEquals("CD_QUEUED", build().path("status").asText());
        String newAttempt = build().at("/cd/attemptId").asText();
        assertNotEquals("old-attempt", newAttempt);
        assertFalse(build().path("cd").has("queueUrl"));
        poller.poll();
        verify(jenkins, never()).trigger(anyMap());
        verify(jenkins).triggerCd(argThat(parameters -> "v2".equals(parameters.get("IMAGE_TAG"))));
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
        verifyNoInteractions(jenkins);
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
        verifyNoInteractions(jenkins, routes);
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
    @Test
    void manualCiAndSchedulerDispatchOnlyOnce() throws Exception {
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        assertEquals("CI_QUEUED", poller.runStage("b1", "CI").path("status").asText());
        poller.runStage("b1", "CI");
        poller.poll();
        verify(jenkins, times(1)).trigger(anyMap());
        verifyNoInteractions(routes);
        verify(jenkins, never()).triggerCd(anyMap());
        assertTrue(build().path("logs").toString().contains("控制台手动触发 CI"));
    }

    @Test
    void manualStagesRejectSkippingReadinessAndCiVerification() throws Exception {
        ObjectNode unfinished = build();
        PipelineSupport.step(unfinished, "gitee-push", "push").put("status", "TODO");
        persist(unfinished);
        for (String stage : List.of("CI", "CD", "GATEWAY", "OTHER")) {
            assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", stage));
        }
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", "CD"));
        assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", "GATEWAY"));
        ObjectNode invalid = build();
        invalid.put("status", "CD_QUEUED");
        persist(invalid);
        assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", "CD"));
        healthyCi(invalid);
        invalid.put("status", "GATEWAY_QUEUED");
        persist(invalid);
        assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", "GATEWAY"));
        verifyNoInteractions(jenkins, routes);
    }

    @Test
    void manualCiRequiresSuccessfulCommandEvidence() throws Exception {
        controller.pushed("b1", "Bearer agent", push(COMMIT));
        ObjectNode pending = build();
        pending.with("checksEvidence").put("exitCode", 1);
        persist(pending);
        assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", "CI"));
        verifyNoInteractions(jenkins, routes);
    }

    @Test
    void manualCdRetryReusesVerifiedImageAndPreservesAttemptHistory() throws Exception {
        ObjectNode failed = build();
        healthyCi(failed);
        failed.put("status", "CD_FAILED").put("failure", "old failure");
        failed.putObject("cd").put("status", "FAILED").put("attemptId", "old-attempt");
        persist(failed);
        assertEquals("CD_QUEUED", poller.runStage("b1", "CD").path("status").asText());
        poller.runStage("b1", "CD");
        assertEquals("CD", build().at("/pipelineAttempts/0/stage").asText());
        assertEquals("old-attempt", build().at("/pipelineAttempts/0/cd/attemptId").asText());
        assertEquals(COMMIT, build().path("commit").asText());
        assertEquals(1, build().path("retryCount").asInt());
        verifyNoInteractions(routes);
        verify(jenkins, never()).trigger(anyMap());
        verify(jenkins, times(1)).triggerCd(argThat(parameters -> "v2".equals(parameters.get("IMAGE_TAG"))));
    }

    @Test
    void manualGatewayPublishesOnceAfterHealthyCd() throws Exception {
        ObjectNode pending = build();
        healthyCi(pending);
        pending.put("status", "GATEWAY_QUEUED");
        pending.putObject("cd").put("status", "SUCCESS");
        persist(pending);
        assertEquals("PUBLISHED", poller.runStage("b1", "GATEWAY").path("status").asText());
        poller.runStage("b1", "GATEWAY");
        poller.poll();
        verify(routes, times(1)).publishDeployment(any());
        verifyNoInteractions(jenkins);
    }

    @Test
    void manualGatewayFailurePersistsForRetry() throws Exception {
        ObjectNode pending = build();
        healthyCi(pending);
        pending.put("status", "GATEWAY_QUEUED");
        pending.putObject("cd").put("status", "SUCCESS");
        persist(pending);
        when(routes.publishDeployment(any())).thenThrow(new IllegalStateException("gateway unavailable"));
        assertEquals("GATEWAY_FAILED", poller.runStage("b1", "GATEWAY").path("status").asText());
        assertEquals("gateway unavailable", build().path("failure").asText());
        // A second failed manual attempt must also persist its history before external work.
        assertEquals("GATEWAY_FAILED", poller.runStage("b1", "GATEWAY").path("status").asText());
        assertEquals(1, build().path("retryCount").asInt());
        assertEquals("GATEWAY", build().at("/pipelineAttempts/0/stage").asText());
        doReturn(1).when(routes).publishDeployment(any());
        assertEquals("PUBLISHED", poller.runStage("b1", "GATEWAY").path("status").asText());
        assertEquals(2, build().path("retryCount").asInt());
        assertEquals("GATEWAY", build().at("/pipelineAttempts/1/stage").asText());
        verifyNoInteractions(jenkins);
    }

    @Test
    void consoleCiAcceptsCompletedPushStageWithoutSeparatePushRequest() throws Exception {
        ObjectNode reported = build();
        reported.put("commit", "");
        persist(reported);
        ObjectNode accepted = poller.runStage("b1", "CI");
        assertEquals("CI_QUEUED", accepted.path("status").asText());
        assertEquals(COMMIT, accepted.path("commit").asText());
        assertEquals(COMMIT, accepted.path("imageTag").asText());
        assertFalse(accepted.path("pipelineSubmittedAt").asText().isBlank());
        poller.runStage("b1", "CI");
        verify(jenkins, times(1)).trigger(argThat(parameters -> COMMIT.equals(parameters.get("GIT_COMMIT"))));
        verifyNoInteractions(routes);
        verify(jenkins, never()).triggerCd(anyMap());
    }

    @Test
    void reportedPushPatchAutomaticallyHandsOffAndRemainsIdempotent() throws Exception {
        ObjectNode pending = build();
        pending.put("commit", "");
        PipelineSupport.step(pending, "gitee-push", "push").put("status", "TODO");
        persist(pending);
        ObjectNode progress = pending.deepCopy();
        PipelineSupport.step(progress, "gitee-push", "push").put("status", "SUCCESS");
        PlatformRecordController recordApi = new PlatformRecordController(records, json, identity);
        JsonNode accepted = recordApi.patch("builds", "b1", json.createObjectNode().set("progress", progress.path("progress")));
        assertEquals("CI_PENDING", accepted.path("status").asText());
        assertEquals(COMMIT, accepted.path("commit").asText());
        assertEquals(COMMIT, accepted.path("imageTag").asText());
        String submittedAt = accepted.path("pipelineSubmittedAt").asText();
        assertFalse(submittedAt.isBlank());
        verifyNoInteractions(jenkins, routes);
        controller.pushed("b1", "Bearer agent", new BuildPushRequest(COMMIT, "main", REPOSITORY, null,
                "report", "report-frontend", "repeated handoff"));
        recordApi.patch("builds", "b1", json.createObjectNode().put("updatedAt", "later"));
        assertEquals(submittedAt, build().path("pipelineSubmittedAt").asText());
        poller.poll();
        poller.runStage("b1", "CI");
        verify(jenkins, times(1)).trigger(anyMap());
    }

    @Test
    void completedPushStillRequiresValidReadinessAndMatchingCommit() throws Exception {
        ObjectNode ready = build();
        for (String missing : List.of("checksEvidence", "todos", "repositoryUrl", "branch")) {
            ObjectNode incomplete = ready.deepCopy();
            incomplete.remove(missing);
            persist(incomplete);
            assertThrows(ResponseStatusException.class, () -> BuildPipelineHandoff.prepare(incomplete), missing);
        }
        ObjectNode mismatch = ready.deepCopy();
        mismatch.put("commit", "b".repeat(40));
        persist(mismatch);
        assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", "CI"));
        ObjectNode openTodo = ready.deepCopy();
        ((ObjectNode) openTodo.withArray("todos").get(0)).put("status", "OPEN");
        persist(openTodo);
        assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", "CI"));
        ObjectNode noPush = ready.deepCopy();
        PipelineSupport.step(noPush, "gitee-push", "push").put("status", "TODO");
        persist(noPush);
        assertThrows(ResponseStatusException.class, () -> poller.runStage("b1", "CI"));
        verifyNoInteractions(jenkins, routes);
    }

    @Test
    void incompletePushPatchRemainsEditableWithoutFabricatingCommit() throws Exception {
        ObjectNode pending = build();
        pending.put("commit", "");
        ((ObjectNode) pending.withArray("todos").get(0)).put("status", "OPEN");
        persist(pending);
        PlatformRecordController recordApi = new PlatformRecordController(records, json, identity);
        JsonNode accepted = recordApi.patch("builds", "b1", json.createObjectNode().put("updatedAt", "later"));
        assertEquals("BUILDING", accepted.path("status").asText());
        assertEquals("", accepted.path("commit").asText());
        assertFalse(accepted.hasNonNull("pipelineSubmittedAt"));
        ObjectNode todoPatch = json.createObjectNode();
        todoPatch.putArray("todos").addObject().put("id", "page").put("status", "DONE");
        assertEquals("CI_PENDING", recordApi.patch("builds", "b1", todoPatch).path("status").asText());
        verifyNoInteractions(jenkins, routes);
    }

    private void startCd() throws Exception {
        ObjectNode ready = build();
        healthyCi(ready);
        PipelineSupport.queueCd(ready);
        persist(ready);
        poller.poll();
        assertEquals("CD_QUEUED", build().path("status").asText());
        assertEquals("QUEUED", build().at("/cd/status").asText());
    }

    private void allocateCdBuild() throws Exception {
        doReturn(new JenkinsClient.Result(200, null,
                "{\"executable\":{\"url\":\"http://jenkins/job/common-cd/3/\",\"number\":3}}")).when(jenkins).get("http://jenkins/queue/cd/api/json");
        poller.poll();
        assertEquals("CD_RUNNING", build().path("status").asText());
    }

    @Test
    void cdPollingErrorsAndRunningResultsNeverResubmitOrPublish() throws Exception {
        startCd();
        when(jenkins.get("http://jenkins/queue/cd/api/json")).thenThrow(new IllegalStateException("temporary failure"));
        poller.poll();
        poller.poll();
        assertEquals("QUEUED", build().at("/cd/status").asText());
        allocateCdBuild();
        when(jenkins.get("http://jenkins/job/common-cd/3/api/json")).thenReturn(new JenkinsClient.Result(200, null, "{\"building\":true}"));
        poller.poll();
        assertEquals("CD_RUNNING", build().path("status").asText());
        verify(jenkins, times(1)).triggerCd(anyMap());
        verifyNoInteractions(routes);
    }

    @Test
    void failedCancelledAndUnstableCdDoNotPublish() throws Exception {
        ObjectNode source = build();
        for (String outcome : List.of("FAILURE", "ABORTED", "UNSTABLE")) {
            persist(source.deepCopy());
            startCd();
            allocateCdBuild();
            when(jenkins.get("http://jenkins/job/common-cd/3/api/json")).thenReturn(new JenkinsClient.Result(200, null, cdResult(outcome)));
            poller.poll();
            assertEquals("CD_FAILED", build().path("status").asText(), outcome);
            assertTrue(build().path("failure").asText().contains(outcome));
        }
        persist(source.deepCopy());
        startCd();
        when(jenkins.get("http://jenkins/queue/cd/api/json")).thenReturn(new JenkinsClient.Result(200, null, "{\"cancelled\":true}"));
        poller.poll();
        assertEquals("CD_FAILED", build().path("status").asText());
        verifyNoInteractions(routes);
    }

    @Test
    void mismatchedOrMissingCdParametersCannotPublish() throws Exception {
        ObjectNode source = build();
        for (boolean missing : List.of(false, true)) {
            persist(source.deepCopy());
            startCd();
            allocateCdBuild();
            ObjectNode result = (ObjectNode) json.readTree(cdResult("SUCCESS"));
            if (missing) result.remove("actions");
            else ((ObjectNode) result.at("/actions/0/parameters/0")).put("value", "wrong-context");
            when(jenkins.get("http://jenkins/job/common-cd/3/api/json")).thenReturn(new JenkinsClient.Result(200, null, result.toString()));
            poller.poll();
            assertEquals("CD_FAILED", build().path("status").asText());
        }
        verifyNoInteractions(routes);
    }

    @Test
    void cdRetryPreservesAllParametersAndArchivedAttempt() throws Exception {
        startCd();
        Map<String, String> original = CdParameters.parameters(build());
        ObjectNode failed = build();
        failed.put("status", "CD_FAILED").put("namespace", "changed").put("containerPort", 1234);
        failed.with("cd").put("status", "FAILED").put("buildUrl", "old-build");
        persist(failed);
        retries.retry("b1");
        poller.poll();
        assertEquals(original, CdParameters.parameters(build()));
        assertEquals("old-build", build().at("/pipelineAttempts/0/cd/buildUrl").asText());
        assertFalse(build().path("cd").has("buildUrl"));
        verify(jenkins, times(2)).triggerCd(original);
        verify(jenkins, never()).trigger(anyMap());
    }

    @Test
    void activeLegacyDeploymentFailsWithRetryGuidance() throws Exception {
        ObjectNode legacy = build();
        healthyCi(legacy);
        legacy.put("status", "CD_RUNNING");
        legacy.putObject("cd").put("status", "RUNNING");
        persist(legacy);
        poller.poll();
        assertEquals("CD_FAILED", build().path("status").asText());
        assertTrue(build().path("failure").asText().contains("重试 CD"));
        verifyNoInteractions(jenkins, routes);
    }

}
