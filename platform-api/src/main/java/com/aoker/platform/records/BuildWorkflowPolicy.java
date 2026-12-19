package com.aoker.platform.records;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Server-owned workflow invariants shared by record updates and CI submission. */
public final class BuildWorkflowPolicy {
    public static final int VERSION = 1;
    private static final Set<String> PIPELINE_FIELDS = Set.of("ci", "cd", "pipelineSubmittedAt", "retryCount",
            "pipelineAttempts", "routeId", "routePath", "publicUrl", "serviceUri", "frontendUrl", "backendUrl", "releasedAt");
    private static final Set<String> RELEASE_FIELDS = Set.of("version", "commit", "branch", "url", "publicUrl",
            "frontendUrl", "backendUrl", "routeId", "serviceUri");

    private BuildWorkflowPolicy() {}

    public static boolean managed(JsonNode build) {
        return build.hasNonNull("component") || build.hasNonNull("workflowPolicyVersion") || build.hasNonNull("ci");
    }

    public static void initialize(ObjectNode build) {
        if (!managed(build)) return;
        if (!build.has("workflowPolicyVersion")) build.put("workflowPolicyVersion", VERSION);
        checkVersion(build);
        if (!build.path("status").asText("BUILDING").equals("BUILDING")) {
            conflict("New builds must start in BUILDING status");
        }
        build.put("status", "BUILDING");
        for (String field : PIPELINE_FIELDS) {
            if (build.has(field) && !build.path(field).asText("").isEmpty()) {
                conflict("Pipeline field is server-owned: " + field);
            }
            if (build.path(field).isContainerNode()) conflict("Pipeline field is server-owned: " + field);
        }
        if (!build.has("progress")) {
            var progress = build.putArray("progress");
            for (String stage : requiredStages(build)) {
                progress.addObject().put("id", stage).put("title", stage).put("phase", "AI").put("status", "TODO");
            }
            progress.addObject().put("id", "ci-build").put("phase", "PIPELINE").put("status", "TODO");
            progress.addObject().put("id", deploymentStage(build)).put("phase", "PIPELINE").put("status", "TODO");
            progress.addObject().put("id", "gateway-publish").put("phase", "PIPELINE").put("status", "TODO");
        }
        validateStages(build);
        for (JsonNode stage : build.path("progress")) {
            if (pipelineStage(stage) && !stage.path("status").asText().equals("TODO")) {
                conflict("Pipeline stages must start in TODO status");
            }
        }
    }

    public static void checkPatch(JsonNode stored, JsonNode candidate) {
        if (!managed(stored)) {
            if (managed(candidate)) conflict("Workflow ownership must be established at build creation");
            return;
        }
        for (String field : List.of("workflowPolicyVersion", "skillVersion", "buildType")) {
            unchanged(stored, candidate, field);
        }
        for (String field : PIPELINE_FIELDS) unchanged(stored, candidate, field);
        boolean submitted = stored.hasNonNull("pipelineSubmittedAt") || stored.hasNonNull("ci");
        boolean ended = !stored.path("status").asText("BUILDING").equals("BUILDING");
        if (submitted || ended) {
            var names = new HashSet<String>();
            stored.fieldNames().forEachRemaining(names::add);
            candidate.fieldNames().forEachRemaining(names::add);
            for (String field : names) {
                if (!Set.of("logs", "updatedAt").contains(field)) unchanged(stored, candidate, field);
            }
            return;
        }
        String status = candidate.path("status").asText();
        if (!Set.of("BUILDING", "FAILED").contains(status)) conflict("Publication status is pipeline-owned");
        validateStages(candidate);
        for (JsonNode stage : stored.path("progress")) {
            if (pipelineStage(stage) && !stage.equals(findStage(candidate, stage.path("id").asText()))) {
                conflict("Pipeline stages are server-owned");
            }
        }
        for (JsonNode stage : candidate.path("progress")) {
            if (pipelineStage(stage) && !stage.equals(findStage(stored, stage.path("id").asText()))) {
                conflict("Pipeline stages are server-owned");
            }
        }
    }

    public static void checkAppPatch(JsonNode stored, JsonNode candidate) {
        if (!stored.hasNonNull("component")) return;
        for (String field : RELEASE_FIELDS) unchanged(stored, candidate, field);
        unchanged(stored, candidate, "pathPrefix");
        if (!stored.path("status").equals(candidate.path("status"))
                && !Set.of("BUILDING", "RUNNING", "OFFLINE", "ARCHIVED").contains(candidate.path("status").asText())) {
            conflict("Application publication status is pipeline-owned");
        }
    }

    public static void initializeApp(JsonNode app) {
        if (!app.hasNonNull("component")) return;
        if (!app.path("status").asText("BUILDING").equals("BUILDING") || app.path("version").asInt() != 0) {
            conflict("Component applications must start without a published release");
        }
        for (String field : RELEASE_FIELDS) {
            if (!Set.of("version").contains(field) && !app.path(field).asText("").isBlank()) {
                conflict("Application release fields are pipeline-owned");
            }
        }
        String pathPrefix = app.path("pathPrefix").asText("");
        if (!pathPrefix.isEmpty() && (!pathPrefix.matches("/[a-z0-9](?:[a-z0-9/-]*[a-z0-9])?")
                || pathPrefix.contains("//") || pathPrefix.contains(".."))) {
            conflict("Invalid application pathPrefix");
        }
    }

    public static void verifyReady(JsonNode build) {
        // Apply readiness checks to every CI entry point, including older API clients.
        if (managed(build)) checkVersion(build);
        validateStages(build);
        for (String required : requiredStages(build)) {
            JsonNode stage = findStage(build, required);
            boolean skipped = required.endsWith("-build") && stage.path("status").asText().equals("SKIPPED");
            if (!stage.path("status").asText().equals("SUCCESS") && !skipped) {
                conflict("Required stage is incomplete: " + required);
            }
        }
        for (JsonNode stage : build.path("progress")) {
            if (stage.path("phase").asText().equals("AI")
                    && !Set.of("SUCCESS", "SKIPPED").contains(stage.path("status").asText())) {
                conflict("AI stage is incomplete: " + stage.path("id").asText());
            }
        }
        JsonNode todos = build.path("todos");
        if (!todos.isArray() || todos.isEmpty()) conflict("At least one completed TODO is required");
        for (JsonNode todo : todos) {
            if (!todo.path("status").asText().equals("DONE")) conflict("All TODOs must be DONE");
        }
        String commit = build.path("commit").asText();
        if (!commit.matches("[a-fA-F0-9]{40}|[a-fA-F0-9]{64}")) conflict("A full Git commit SHA is required");
        JsonNode evidence = build.path("checksEvidence");
        if (!evidence.path("commit").asText().equals(commit) || !evidence.path("exitCode").isIntegralNumber()
                || evidence.path("exitCode").asInt(-1) != 0 || !evidence.path("cleanWorktree").asBoolean()
                || !evidence.path("command").isArray() || evidence.path("command").isEmpty()
                || evidence.path("completedAt").asText().isBlank()) {
            conflict("Successful command evidence for the submitted commit is required");
        }
    }

    private static void checkVersion(JsonNode build) {
        if (build.has("workflowPolicyVersion") && (!build.path("workflowPolicyVersion").isIntegralNumber()
                || build.path("workflowPolicyVersion").asInt() != VERSION)) {
            conflict("Unsupported workflow policy version");
        }
    }

    private static List<String> requiredStages(JsonNode build) {
        String repository = build.path("buildType").asText().equals("maintenance") ? "repository-inspect" : "repository-create";
        String component = build.path("component").asText();
        if (Set.of("frontend", "backend").contains(component)) {
            return List.of("requirements", repository, component + "-build", "checks", "gitee-push");
        }
        return List.of("requirements", repository, "backend-build", "frontend-build", "checks", "gitee-push");
    }

    private static String deploymentStage(JsonNode build) {
        return build.path("component").asText().equals("frontend") ? "frontend-deploy" : "backend-deploy";
    }

    private static void validateStages(JsonNode build) {
        if (!build.path("progress").isArray()) conflict("Build progress must be an array");
        var ids = new HashSet<String>();
        for (JsonNode stage : build.path("progress")) {
            String id = stage.path("id").asText();
            if (id.isBlank() || !ids.add(id)) conflict("Stage ids must be unique and nonempty");
            if (!Set.of("AI", "PIPELINE").contains(stage.path("phase").asText())) conflict("Invalid stage phase");
            if (!Set.of("TODO", "RUNNING", "SUCCESS", "FAILED", "SKIPPED").contains(stage.path("status").asText())) {
                conflict("Invalid stage status");
            }
        }
        for (String id : requiredStages(build)) {
            if (!findStage(build, id).path("phase").asText().equals("AI")) conflict("Required AI stage is missing: " + id);
        }
        for (String id : List.of(deploymentStage(build), "gateway-publish")) {
            if (!findStage(build, id).path("phase").asText().equals("PIPELINE")) conflict("Required pipeline stage is missing: " + id);
        }
    }

    private static boolean pipelineStage(JsonNode stage) {
        String id = stage.path("id").asText();
        return stage.path("phase").asText().equals("PIPELINE")
                || Set.of("ci-build", "backend-deploy", "frontend-deploy", "gateway-publish").contains(id);
    }

    private static JsonNode findStage(JsonNode build, String id) {
        for (JsonNode stage : build.path("progress")) {
            if (stage.path("id").asText().equals(id)) return stage;
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    private static void unchanged(JsonNode stored, JsonNode candidate, String field) {
        if (!stored.path(field).equals(candidate.path(field))) conflict("Server-owned or immutable field: " + field);
    }

    private static void conflict(String message) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
