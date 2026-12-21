package com.aoker.platform.cicd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CdParametersTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CdParameters defaults = new CdParameters("124.222.172.18:80", "library", "default", 1, 80, 8080, 0);

    private ObjectNode build(String component) {
        ObjectNode build = json.createObjectNode().put("appId", "report-" + component).put("component", component);
        build.putObject("ci").put("imageTag", "checked-image");
        return build;
    }

    @Test
    void defaultsProduceExactlyTheSevenJenkinsParameters() {
        ObjectNode backend = build("backend");
        defaults.snapshot(backend);
        assertEquals(Map.of("APP_NAME", "report-backend", "IMAGE_TAG", "checked-image",
                "HARBOR_HOST", "124.222.172.18:80", "HARBOR_PROJECT", "library", "NAMESPACE", "default",
                "REPLICAS", "1", "CONTAINER_PORT", "8080"), CdParameters.parameters(backend));
        assertEquals(8080, backend.at("/cd/servicePort").asInt());
        ObjectNode frontend = build("frontend");
        defaults.snapshot(frontend);
        assertEquals("80", CdParameters.parameters(frontend).get("CONTAINER_PORT"));
        assertEquals(80, frontend.at("/cd/servicePort").asInt());
    }

    @Test
    void applicationOverridesAndFixedServicePortAreSupported() {
        ObjectNode build = build("backend").put("namespace", "apps").put("containerPort", 9090)
                .put("servicePort", 80).put("replicas", 3).put("harborHost", "registry.internal:5000").put("harborProject", "business");
        defaults.snapshot(build);
        Map<String, String> p = CdParameters.parameters(build);
        assertEquals("9090", p.get("CONTAINER_PORT"));
        assertEquals("apps", p.get("NAMESPACE"));
        assertEquals("3", p.get("REPLICAS"));
        assertEquals("registry.internal:5000", p.get("HARBOR_HOST"));
        assertEquals("business", p.get("HARBOR_PROJECT"));
        assertEquals(80, build.at("/cd/servicePort").asInt());
        ObjectNode configured = build("backend");
        new CdParameters("registry", "library", "default", 1, 80, 8080, 80).snapshot(configured);
        assertEquals(80, configured.at("/cd/servicePort").asInt());
    }

    @Test
    void invalidNumbersAndIdentifiersFailBeforeSubmission() {
        for (String field : new String[]{"replicas", "containerPort", "servicePort"}) {
            ObjectNode build = build("backend").put(field, 0);
            assertThrows(IllegalArgumentException.class, () -> defaults.snapshot(build), field);
            build.put(field, "8080");
            assertThrows(IllegalArgumentException.class, () -> defaults.snapshot(build), field);
            build.put(field, 4294967297L);
            assertThrows(IllegalArgumentException.class, () -> defaults.snapshot(build), field);
        }
        for (String field : new String[]{"appId", "namespace", "harborHost", "harborProject"}) {
            ObjectNode build = build("backend").put(field, "bad value;cmd");
            assertThrows(IllegalArgumentException.class, () -> defaults.snapshot(build), field);
        }
    }

    @Test
    void snapshotDoesNotDriftAfterGlobalOrApplicationSettingsChange() {
        ObjectNode build = build("backend");
        defaults.snapshot(build);
        Map<String, String> original = CdParameters.parameters(build);
        build.put("namespace", "other").put("replicas", 7);
        new CdParameters("new-registry", "new-project", "new-ns", 9, 8081, 9090, 80).snapshot(build);
        assertEquals(original, CdParameters.parameters(build));
    }
}
