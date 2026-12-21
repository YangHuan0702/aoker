package com.aoker.platform.records;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Component
public class ApplicationIdentity {
    private final PlatformRecordMapper records;
    private final ObjectMapper json;

    public ApplicationIdentity(PlatformRecordMapper records, ObjectMapper json) {
        this.records = records;
        this.json = json;
    }

    public void validateApplication(ObjectNode app) {
        String systemId = app.path("systemId").asText("");
        String component = app.path("component").asText("");
        if (systemId.isEmpty() && component.isEmpty()) return;
        String appId = app.path("id").asText("");
        if (!systemId.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")
                || !List.of("frontend", "backend").contains(component)
                || !appId.equals(systemId + "-" + component) || appId.length() > 53) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Component apps require systemId and appId=<systemId>-<frontend|backend>, up to 53 characters");
        }
        String repository = app.path("repositoryUrl").asText("");
        if (repository.isBlank()) return;
        for (PlatformRecord row : records.findScoped("apps", systemId, null)) {
            JsonNode peer = read(row);
            if (!appId.equals(row.id()) && sameRepository(repository, peer.path("repositoryUrl").asText(""))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Frontend and backend require separate repositories");
            }
        }
    }

    public void validateBuild(ObjectNode build) {
        String appId = build.path("appId").asText("");
        PlatformRecord row = records.findOne("apps", appId);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Build requires a registered appId");
        }
        JsonNode app = read(row);
        for (String field : List.of("systemId", "component")) {
            String registered = app.path(field).asText("");
            String supplied = build.path(field).asText("");
            if (!supplied.isEmpty() && !supplied.equals(registered)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Build " + field + " differs from registered application");
            }
            if (!registered.isEmpty()) build.put(field, registered);
        }
        String registeredRepo = app.path("repositoryUrl").asText("");
        String suppliedRepo = build.path("repositoryUrl").asText("");
        if (!registeredRepo.isBlank() && !suppliedRepo.isBlank() && !sameRepository(registeredRepo, suppliedRepo)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Build repository differs from registered application");
        }
        if (suppliedRepo.isBlank() && !registeredRepo.isBlank()) build.put("repositoryUrl", registeredRepo);
        String registeredPrefix = app.path("pathPrefix").asText("");
        String suppliedPrefix = build.path("pathPrefix").asText("");
        if (!registeredPrefix.isBlank() && !suppliedPrefix.isBlank() && !registeredPrefix.equals(suppliedPrefix)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Build pathPrefix differs from registered application");
        }
        if (suppliedPrefix.isBlank() && !registeredPrefix.isBlank()) build.put("pathPrefix", registeredPrefix);
        for (String field : List.of("namespace", "harborHost", "harborProject", "replicas", "containerPort", "servicePort")) {
            if (!build.hasNonNull(field) && app.hasNonNull(field)) build.set(field, app.get(field));
        }
        ObjectNode application = ((ObjectNode) app).deepCopy();
        application.put("repositoryUrl", build.path("repositoryUrl").asText(""));
        validateApplication(application);
    }

    public void checkImmutable(JsonNode stored, JsonNode candidate) {
        for (String field : List.of("id", "appId", "systemId", "component", "pathPrefix")) {
            if (!stored.path(field).asText("").equals(candidate.path(field).asText(""))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Application/build identity is immutable: " + field);
            }
        }
        String repository = stored.path("repositoryUrl").asText("");
        if (!repository.isBlank() && !sameRepository(repository, candidate.path("repositoryUrl").asText(""))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Registered repository is immutable");
        }
    }

    public static boolean sameRepository(String first, String second) {
        return repositoryKey(first).equals(repositoryKey(second));
    }

    private static String repositoryKey(String url) {
        return url.trim().replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://", "")
                .replaceFirst("^[^/@]+@", "").replaceFirst("^([^/]+):", "$1/")
                .replaceFirst("/+$", "").replaceFirst("\\.git$", "");
    }

    private JsonNode read(PlatformRecord row) {
        try {
            return json.readTree(row.payload());
        } catch (Exception e) {
            throw new IllegalStateException("Invalid stored JSON", e);
        }
    }
}
