package com.aoker.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HelmDeploymentServiceTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();
    private final LinkedBlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> authorization = new LinkedBlockingQueue<>();
    private HttpServer callbacks;

    @BeforeEach
    void listenForCallbacks() throws Exception {
        callbacks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        callbacks.createContext("/events", exchange -> {
            events.add(json.readTree(exchange.getRequestBody()));
            authorization.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        callbacks.start();
    }

    @AfterEach
    void stopCallbacks() {
        callbacks.stop(0);
    }

    @Test
    void publishesWithNamespacedCredentialsWithoutCreatingNamespace() throws Exception {
        // Model a cluster identity that cannot create cluster-scoped namespaces.
        Path helm = executable("""
                for arg in "$@"; do
                    if [ "$arg" = "--create-namespace" ]; then
                        echo 'namespaces is forbidden: cannot create namespaces' >&2
                        exit 1
                    fi
                done
                echo '{"info":{"status":"deployed"}}'
                """);
        service(helm, false).deploy(request());

        JsonNode completed = terminalEvent();
        assertEquals("PUBLISHED", completed.path("status").asText());
        assertEquals(0, completed.path("exitCode").asInt());
        assertTrue(authorization.stream().allMatch("Bearer callback-token"::equals));
    }

    @Test
    void canStillCreateNamespaceWhenExplicitlyEnabled() throws Exception {
        Path helm = executable("""
                if [ "$1" = "upgrade" ]; then
                    case " $* " in
                        *" --create-namespace "*) ;;
                        *) echo 'namespace was not provisioned'; exit 1 ;;
                    esac
                fi
                echo '{"info":{"status":"deployed"}}'
                """);
        service(helm, true).deploy(request());

        assertEquals("PUBLISHED", terminalEvent().path("status").asText());
    }

    @Test
    void reportsFailedHelmCommandWithoutClaimingPublication() throws Exception {
        Path helm = executable("echo 'application deployment failed'; exit 17\n");
        service(helm, false).deploy(request());

        JsonNode failed = terminalEvent();
        assertEquals("CD_FAILED", failed.path("status").asText());
        assertEquals(17, failed.path("exitCode").asInt());
        assertTrue(failed.path("message").asText().contains("application deployment failed"));
        assertTrue(events.isEmpty());
    }

    private HelmDeploymentService service(Path helm, boolean createNamespace) {
        return new HelmDeploymentService(RestClient.builder(), json, "callback-token", helm.toString(), createNamespace);
    }

    private DeployRequest request() {
        return new DeployRequest("build-1", "demo-backend", "demo-backend", "aoker-apps",
                "/charts/demo", "commit-123", "http://127.0.0.1:" + callbacks.getAddress().getPort() + "/events",
                "demo", "attempt-1");
    }

    private Path executable(String body) throws Exception {
        Path helm = directory.resolve("helm");
        Files.writeString(helm, "#!/bin/sh\nset -eu\n" + body);
        assertTrue(helm.toFile().setExecutable(true));
        return helm;
    }

    private JsonNode terminalEvent() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            JsonNode event = events.poll(1, TimeUnit.SECONDS);
            if (event != null && (event.path("status").asText().equals("PUBLISHED")
                    || event.path("status").asText().equals("CD_FAILED"))) {
                return event;
            }
        }
        return fail("No terminal deployment callback received");
    }
}
