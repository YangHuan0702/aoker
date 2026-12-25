package com.aoker.platform.records;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlatformRecordControllerTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformRecordMapper records = mock(PlatformRecordMapper.class);
    private final PlatformRecordController controller = new PlatformRecordController(records, json,
            new ApplicationIdentity(records, json));
    private PlatformRecord app;

    @BeforeEach
    void setup() {
        app = new PlatformRecord("apps", "report-frontend", """
                {"id":"report-frontend","systemId":"report","component":"frontend",
                 "repositoryUrl":"https://gitee.com/team/report-frontend.git"}
                """);
        when(records.findOne("apps", "report-frontend")).thenReturn(app);
        when(records.lockOne("apps", "report-frontend")).thenReturn(app);
        when(records.insert(any())).thenReturn(1);
    }

    @Test
    void buildDerivesSystemAndComponentFromRegisteredApp() throws Exception {
        JsonNode created = controller.create("builds", json.readTree("""
                {"id":"b1","appId":"report-frontend"}
                """));
        assertEquals("report", created.path("systemId").asText());
        assertEquals("frontend", created.path("component").asText());
        assertEquals("https://gitee.com/team/report-frontend.git", created.path("repositoryUrl").asText());
        verify(records).insert(new PlatformRecord("builds", "b1", created.toString()));
    }

    @Test
    void buildInheritsRegisteredPathPrefixAndRejectsDifferentPrefix() throws Exception {
        app = new PlatformRecord("apps", "report-frontend", """
                {"id":"report-frontend","systemId":"report","component":"frontend",
                 "repositoryUrl":"https://gitee.com/team/report-frontend.git","pathPrefix":"/reports"}
                """);
        when(records.findOne("apps", "report-frontend")).thenReturn(app);
        JsonNode created = controller.create("builds", json.readTree("""
                {"id":"b1","appId":"report-frontend"}
                """));
        assertEquals("/reports", created.path("pathPrefix").asText());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, () ->
                controller.create("builds", json.readTree("""
                        {"id":"b2","appId":"report-frontend","pathPrefix":"/other"}
                        """))).getStatusCode());
    }

    @Test
    void componentRegistrationAcceptsAndProtectsPathPrefix() throws Exception {
        JsonNode created = controller.create("apps", json.readTree("""
                {"id":"report-backend","systemId":"report","component":"backend",
                 "pathPrefix":"/reports","status":"BUILDING"}
                """));
        assertEquals("/reports", created.path("pathPrefix").asText());
        when(records.findOne("apps", "report-backend"))
                .thenReturn(new PlatformRecord("apps", "report-backend", created.toString()));
        when(records.lockOne("apps", "report-backend"))
                .thenReturn(new PlatformRecord("apps", "report-backend", created.toString()));
        assertThrows(ResponseStatusException.class, () -> controller.patch("apps", "report-backend",
                json.readTree("{\"pathPrefix\":\"/changed\"}")));
    }

    @Test
    void buildRejectsDifferentSystemComponentRepositoryAndUnknownApp() throws Exception {
        for (String extra : List.of("\"systemId\":\"other\"", "\"component\":\"backend\"",
                "\"repositoryUrl\":\"https://gitee.com/team/other.git\"")) {
            JsonNode request = json.readTree("{\"id\":\"b1\",\"appId\":\"report-frontend\"," + extra + "}");
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> controller.create("builds", request)).getStatusCode());
        }
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> controller.create("builds", json.readTree("{\"id\":\"b1\",\"appId\":\"unknown\"}"))).getStatusCode());
        verify(records, never()).insert(any());
    }

    @Test
    void registrationRequiresConsistentIdentityAndSeparateRepositories() throws Exception {
        assertThrows(ResponseStatusException.class, () -> controller.create("apps", json.readTree("""
                {"id":"wrong","systemId":"report","component":"frontend"}
                """)));
        when(records.findScoped("apps", "report", null)).thenReturn(List.of(app));
        var conflict = assertThrows(ResponseStatusException.class, () -> controller.create("apps", json.readTree("""
                {"id":"report-backend","systemId":"report","component":"backend",
                 "repositoryUrl":"git@gitee.com:team/report-frontend.git"}
                """)));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        verify(records, never()).insert(any());
    }

    @Test
    void registrationLocksSystemBeforeCheckingRepositoryAndInserting() throws Exception {
        when(records.findScoped("apps", "report", null)).thenReturn(List.of(app));
        controller.create("apps", json.readTree("""
                {"id":"report-backend","systemId":"report","component":"backend",
                 "repositoryUrl":"https://gitee.com/team/report-backend.git"}
                """));
        var order = inOrder(records);
        order.verify(records).lockSystem("report");
        order.verify(records).findScoped("apps", "report", null);
        order.verify(records).insert(any());
    }

    @Test
    void buildCannotClaimPeerRepositoryWhenOwnAppRepositoryIsPending() throws Exception {
        when(records.findOne("apps", "report-backend")).thenReturn(new PlatformRecord("apps", "report-backend", """
                {"id":"report-backend","systemId":"report","component":"backend"}
                """));
        when(records.findScoped("apps", "report", null)).thenReturn(List.of(app));
        assertThrows(ResponseStatusException.class, () -> controller.create("builds", json.readTree("""
                {"id":"b1","appId":"report-backend","repositoryUrl":"git@gitee.com:team/report-frontend.git"}
                """)));
        verify(records, never()).insert(any());
    }

    @Test
    void patchProtectsApplicationAndBuildOwnership() throws Exception {
        PlatformRecord build = new PlatformRecord("builds", "b1", """
                {"id":"b1","appId":"report-frontend","systemId":"report","component":"frontend"}
                """);
        when(records.lockOne("builds", "b1")).thenReturn(build);
        for (String patch : List.of("{\"id\":\"b2\"}", "{\"appId\":\"report-backend\"}",
                "{\"systemId\":\"other\"}", "{\"systemId\":null}", "{\"component\":\"backend\"}")) {
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> controller.patch("builds", "b1", json.readTree(patch))).getStatusCode());
        }
        assertThrows(ResponseStatusException.class,
                () -> controller.patch("apps", "report-frontend", json.readTree("{\"systemId\":\"other\"}")));
        assertThrows(ResponseStatusException.class,
                () -> controller.patch("apps", "report-frontend", json.readTree("{\"repositoryUrl\":\"other\"}")));
        verify(records, never()).upsert(any());
    }

    @Test
    void patchPreservesIdentityWhileUpdatingStatus() throws Exception {
        JsonNode result = controller.patch("apps", "report-frontend", json.readTree("{\"status\":\"OFFLINE\"}"));
        assertEquals("report", result.path("systemId").asText());
        assertEquals("OFFLINE", result.path("status").asText());
        verify(records).upsert(new PlatformRecord("apps", "report-frontend", result.toString()));
    }

    @Test
    void duplicateApplicationAndBuildIdsReturnConflict() throws Exception {
        when(records.insert(any())).thenReturn(0);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> controller.create("apps", json.readTree(app.payload()))).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> controller.create("builds", json.readTree("{\"id\":\"b1\",\"appId\":\"report-frontend\"}"))).getStatusCode());
        verify(records, never()).upsert(any());
    }

    @Test
    void listAndDetailUseSystemAndAppScope() throws Exception {
        when(records.findScoped("apps", "report", "report-frontend")).thenReturn(List.of(app));
        assertEquals("report-frontend", controller.list("apps", "report", "report-frontend").getFirst().path("id").asText());
        assertEquals("report", controller.get("apps", "report-frontend", "report", "report-frontend").path("systemId").asText());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> controller.get("apps", "report-frontend", "other", "report-frontend")).getStatusCode());
        assertThrows(ResponseStatusException.class,
                () -> controller.get("apps", "report-frontend", "report", "report-backend"));
        verify(records).findScoped("apps", "report", "report-frontend");
    }

    @Test
    void managedBuildCannotForgePublicationThroughRecordApis() throws Exception {
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) controller.create("builds", json.readTree("{\"id\":\"b1\",\"appId\":\"report-frontend\"}"));
        when(records.lockOne("builds", "b1")).thenReturn(new PlatformRecord("builds", "b1", data.toString()));
        for (String patch : List.of("{\"status\":\"PUBLISHED\"}", "{\"ci\":{\"status\":\"SUCCESS\"}}",
                "{\"workflowPolicyVersion\":null}", "{\"cd\":{\"status\":\"SUCCESS\"}}", "{\"publicUrl\":\"https://fake\"}")) {
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> controller.patch("builds", "b1", json.readTree(patch))).getStatusCode());
        }
        var progress = data.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) progress.withArray("progress").get(0)).put("phase", "PIPELINE");
        assertThrows(ResponseStatusException.class, () -> controller.patch("builds", "b1", progress));
        var gateway = data.deepCopy();
        for (JsonNode stage : gateway.path("progress")) {
            if (stage.path("id").asText().equals("gateway-publish")) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) stage).put("status", "SUCCESS");
            }
        }
        assertThrows(ResponseStatusException.class, () -> controller.patch("builds", "b1", gateway));
        verify(records, never()).upsert(any());
    }

    @Test
    void submittedBuildAcceptsLogsAndRejectsRewritingSourceOrChecklist() throws Exception {
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) controller.create("builds", json.readTree("{\"id\":\"b1\",\"appId\":\"report-frontend\"}"));
        data.put("status", "CI_RUNNING").put("pipelineSubmittedAt", "now").put("commit", "a".repeat(40));
        when(records.lockOne("builds", "b1")).thenReturn(new PlatformRecord("builds", "b1", data.toString()));
        controller.patch("builds", "b1", json.readTree("{\"logs\":[{\"message\":\"still waiting\"}]}"));
        for (String patch : List.of("{\"commit\":\"other\"}", "{\"todos\":[]}", "{\"checksEvidence\":{}}")) {
            assertThrows(ResponseStatusException.class, () -> controller.patch("builds", "b1", json.readTree(patch)));
        }
    }

    @Test
    void componentAppCannotClaimPublishedRelease() throws Exception {
        assertThrows(ResponseStatusException.class, () -> controller.create("apps", json.readTree("{\"id\":\"new-frontend\",\"systemId\":\"new\",\"component\":\"frontend\",\"status\":\"PUBLISHED\"}")));
        assertThrows(ResponseStatusException.class, () -> controller.patch("apps", "report-frontend", json.readTree("{\"status\":\"PUBLISHED\"}")));
    }

    @Test
    void legacyApplicationAndBuildRemainSupported() throws Exception {
        PlatformRecord legacy = new PlatformRecord("apps", "legacy", "{\"id\":\"legacy\",\"name\":\"Legacy\"}");
        when(records.findOne("apps", "legacy")).thenReturn(legacy);
        controller.create("apps", json.readTree(legacy.payload()));
        JsonNode build = controller.create("builds", json.readTree("{\"id\":\"old-build\",\"appId\":\"legacy\"}"));
        assertFalse(build.has("systemId"));
        assertEquals("legacy", build.path("appId").asText());
    }

    @Test
    void aiApplicationCreationPersistsInitialPromptSnapshotAtomically() throws Exception {
        JsonNode created = controller.create("aiapps", json.readTree("""
                {"id":"support-bot","name":"Support bot","modelId":"chat-v1",
                 "systemPrompt":"Be helpful","knowledgeIds":["handbook"],"toolIds":["lookup"]}
                """));
        assertEquals(1, created.path("promptVersion").asInt());
        verify(records).insert(argThat(row -> row.resource().equals("prompt_versions")
                && row.id().equals("support-bot-v1")
                && row.payload().contains("Be helpful") && row.payload().contains("lookup")));
    }

    @Test
    void aiApplicationPromptChangesCreateNextImmutableVersion() throws Exception {
        PlatformRecord stored = new PlatformRecord("aiapps", "support-bot", """
                {"id":"support-bot","name":"Support bot","modelId":"chat-v1","systemPrompt":"Old prompt",
                 "knowledgeIds":["handbook"],"toolIds":[],"promptVersion":3,"status":"DRAFT"}
                """);
        when(records.lockOne("aiapps", "support-bot")).thenReturn(stored);
        JsonNode updated = controller.patch("aiapps", "support-bot", json.readTree("""
                {"systemPrompt":"New prompt"}
                """));
        assertEquals(4, updated.path("promptVersion").asInt());
        assertEquals("New prompt", updated.path("systemPrompt").asText());
        verify(records).insert(argThat(row -> row.resource().equals("prompt_versions")
                && row.id().equals("support-bot-v4") && row.payload().contains("New prompt")));
        verify(records).upsert(argThat(row -> row.resource().equals("aiapps")
                && row.payload().contains("\"promptVersion\":4")));
    }
}
