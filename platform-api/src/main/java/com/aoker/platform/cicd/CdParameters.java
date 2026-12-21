package com.aoker.platform.cicd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Creates an immutable deployment parameter snapshot for each Jenkins CD attempt. */
@Component
public class CdParameters {
    private final String harborHost;
    private final String harborProject;
    private final String namespace;
    private final int replicas;
    private final int frontendPort;
    private final int backendPort;
    private final int servicePort;

    public CdParameters(@Value("${platform.cd.harbor-host:124.222.172.18:80}") String harborHost,
                        @Value("${platform.cd.harbor-project:library}") String harborProject,
                        @Value("${platform.cd.namespace:default}") String namespace,
                        @Value("${platform.cd.replicas:1}") int replicas,
                        @Value("${platform.cd.frontend-port:80}") int frontendPort,
                        @Value("${platform.cd.backend-port:8080}") int backendPort,
                        @Value("${platform.cd.service-port:0}") int servicePort) {
        this.harborHost = harborHost;
        this.harborProject = harborProject;
        this.namespace = namespace;
        this.replicas = replicas;
        this.frontendPort = frontendPort;
        this.backendPort = backendPort;
        this.servicePort = servicePort;
    }

    public void snapshot(ObjectNode build) {
        ObjectNode cd = build.with("cd");
        if (cd.path("parameters").isObject()) return; // Retry reuses the previously verified deployment context.
        String app = text(build, "appId", "");
        String tag = build.path("ci").path("imageTag").asText(build.path("imageTag").asText());
        String host = text(build, "harborHost", harborHost);
        String project = text(build, "harborProject", harborProject);
        String targetNamespace = text(build, "namespace", namespace);
        int count = number(build, "replicas", replicas, 1, 10000);
        int port = number(build, "containerPort", "frontend".equals(build.path("component").asText()) ? frontendPort : backendPort, 1, 65535);
        int targetPort = number(build, "servicePort", servicePort == 0 ? port : servicePort, 1, 65535);
        if (!app.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
                || !tag.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
                || !host.matches("[A-Za-z0-9][A-Za-z0-9.:-]*")
                || !project.matches("[a-z0-9]+(?:[._-][a-z0-9]+)*")
                || !targetNamespace.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) {
            throw new IllegalArgumentException("Invalid Jenkins CD application, image, Harbor or namespace configuration");
        }
        cd.putObject("parameters").put("APP_NAME", app).put("IMAGE_TAG", tag)
                .put("HARBOR_HOST", host).put("HARBOR_PROJECT", project)
                .put("NAMESPACE", targetNamespace).put("REPLICAS", String.valueOf(count))
                .put("CONTAINER_PORT", String.valueOf(port));
        cd.put("servicePort", targetPort).put("provider", "JENKINS");
    }

    public static Map<String, String> parameters(JsonNode build) {
        JsonNode p = build.path("cd").path("parameters");
        return Map.of("APP_NAME", p.path("APP_NAME").asText(), "IMAGE_TAG", p.path("IMAGE_TAG").asText(),
                "HARBOR_HOST", p.path("HARBOR_HOST").asText(), "HARBOR_PROJECT", p.path("HARBOR_PROJECT").asText(),
                "NAMESPACE", p.path("NAMESPACE").asText(), "REPLICAS", p.path("REPLICAS").asText(),
                "CONTAINER_PORT", p.path("CONTAINER_PORT").asText());
    }

    private static String text(JsonNode build, String field, String fallback) {
        return build.path(field).isMissingNode() || build.path(field).isNull() ? fallback : build.path(field).asText();
    }

    private static int number(JsonNode build, String field, int fallback, int minimum, int maximum) {
        JsonNode value = build.path(field);
        if (!value.isMissingNode() && !value.isNull() && (!value.isIntegralNumber() || !value.canConvertToInt())) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        int result = value.isIntegralNumber() ? value.asInt() : fallback;
        if (result < minimum || result > maximum) throw new IllegalArgumentException("Invalid deployment " + field);
        return result;
    }
}
