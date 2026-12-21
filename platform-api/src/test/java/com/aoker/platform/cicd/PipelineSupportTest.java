package com.aoker.platform.cicd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PipelineSupportTest {
    private final ObjectMapper json = new ObjectMapper();

    private ObjectNode build(String component) {
        return json.createObjectNode().put("id", "b1").put("component", component)
                .put("appId", "report-" + component).put("systemId", "report")
                .put("repositoryUrl", "https://gitee.com/team/report-" + component + ".git")
                .put("branch", "main").put("commit", "a".repeat(40)).put("imageTag", "v1");
    }

    @Test
    void ciUsesApplicationComponentForBothProjectTypes() {
        for (String component : List.of("backend", "frontend")) {
            ObjectNode build = build(component);
            PipelineSupport.queueCi(build);
            assertEquals(component, build.at("/ci/projectType").asText());
            assertEquals(component, PipelineSupport.ciParameters(build).get("PROJECT_TYPE"));
        }
    }

    @Test
    void queuedBuildsBeforeUpgradeStillSendProjectType() {
        ObjectNode build = build("frontend");
        build.put("status", "CI_PENDING");
        build.putObject("ci").put("status", "PENDING").put("imageTag", "previous-tag");
        assertEquals("frontend", PipelineSupport.ciParameters(build).get("PROJECT_TYPE"));
        assertEquals("previous-tag", PipelineSupport.ciParameters(build).get("IMAGE_TAG"));
    }

    @Test
    void missingOrInvalidComponentCannotSubmitCi() {
        for (String component : List.of("", "Backend", "service")) {
            ObjectNode build = build(component);
            if (component.isEmpty()) build.remove("component");
            build.putObject("cd").put("status", "SUCCESS");
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                    () -> PipelineSupport.ciParameters(build)).getStatusCode());
            assertThrows(ResponseStatusException.class, () -> PipelineSupport.queueCi(build));
            assertFalse(build.has("ci"));
            assertEquals("SUCCESS", build.at("/cd/status").asText());
        }
    }
}
