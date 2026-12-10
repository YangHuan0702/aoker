import com.aoker.executor.CallbackReporter;
import com.aoker.platform.executor.*;
import com.aoker.platform.gateway.*;
import com.aoker.platform.records.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Dependency-free integration checks. Run with checks/run_checks.py after Maven compilation. */
class LifecycleChecks {
    static final ObjectMapper json = new ObjectMapper();
    static final Map<String, PlatformRecord> stored = new HashMap<>();
    static final Map<String, GatewayRoute> routes = new HashMap<>();
    static final Map<String, String> slots = new HashMap<>();
    static int submitted;

    public static void main(String[] args) throws Exception {
        var records = proxy(PlatformRecordMapper.class, (method, a) -> switch (method) {
            case "findOne", "lockOne" -> stored.get(a[0] + "/" + a[1]);
            case "upsert" -> { var r = (PlatformRecord) a[0]; stored.put(r.resource() + "/" + r.id(), r); yield 1; }
            case "patch" -> {
                String key = a[0] + "/" + a[1];
                var value = (ObjectNode) json.readTree(stored.get(key).payload());
                value.setAll((ObjectNode) json.readTree((String) a[2]));
                stored.put(key, new PlatformRecord((String) a[0], (String) a[1], value.toString())); yield 1;
            }
            default -> throw new AssertionError(method);
        });
        var routeMapper = proxy(GatewayRouteMapper.class, (method, a) -> switch (method) {
            case "findById" -> routes.get(a[0]);
            case "publishDeployment" -> { var route = (GatewayRoute) a[0]; routes.put(route.id(), route); yield 1; }
            default -> throw new AssertionError("Publication must not temporarily save a DRAFT: " + method);
        });
        var slotMapper = proxy(DeploymentSlotMapper.class, (method, a) -> switch (method) {
            case "claim" -> {
                if (slots.containsKey(a[0]) || slots.containsValue(a[1])) yield 0;
                slots.put((String) a[0], (String) a[1]); yield 1;
            }
            case "release" -> { slots.values().removeIf(a[0]::equals); yield 1; }
            default -> throw new AssertionError(method);
        });
        var client = new ExecutorClient(RestClient.builder(), "http://unused", "secret") {
            @Override public void submit(ExecutorSubmission request) { submitted++; }
        };
        var controller = new ExecutorJobController(client, records, routeMapper, slotMapper, json,
                "http://platform/api/executor/jobs", "callback", "api", "http://localhost:8081");
        stored.put("apps/demo", new PlatformRecord("apps", "demo", "{\"id\":\"demo\",\"status\":\"PUBLISHED\",\"version\":3}"));
        var production = new GatewayRoute("app-demo", "apps.local", "/demo/**", "http://old:8080",
                12, false, true, 55, 0, false, "PUBLISHED", "alice", 1);
        routes.put(production.id(), production);

        seed("preview", 4);
        controller.create("Bearer api", job("preview", "feature/csv"));
        check(build("preview").path("logs").size() == 2, "Keep development logs when submitting");
        check(build("preview").path("todos").size() == 1, "Keep TODO and baseline metadata");
        check(build("preview").path("baseCommit").asText().equals("baseline"), "Keep baseline commit");
        seed("concurrent", 5);
        reject(() -> controller.create("Bearer api", job("concurrent", "feature/csv")), 409);
        check(submitted == 1, "Reject concurrent deployment in same channel before submitting");
        var event = new ExecutorEvent("docker-build", "ERROR", "compiler diagnostic", "2026-12-10T00:00:00Z", "same", null, 2, 45L);
        controller.event("preview", "Bearer callback", event);
        controller.event("preview", "Bearer callback", event);
        check(build("preview").path("logs").size() == 3, "Callback replay must deduplicate events");
        check(build("preview").path("logs").get(2).path("exitCode").asInt() == 2, "Persist command exit code");
        controller.status("preview", "Bearer callback", success("http://preview:8080"));
        check(build("preview").path("status").asText().equals("PUBLISHED"), "Healthy preview is published");
        String previewId = build("preview").path("routeId").asText();
        check(routes.get(previewId).stripPrefix() == 3, "Strip all generated preview path segments");
        check(routes.get("app-demo").uri().equals("http://old:8080"), "Preview must preserve production route");
        check(json.readTree(stored.get("apps/demo").payload()).path("version").asInt() == 3, "Preview must preserve active version");
        reject(() -> controller.create("Bearer api", job("preview", "feature/csv")), 409);

        seed("failed", 5);
        controller.create("Bearer api", job("failed", "main"));
        controller.status("failed", "Bearer callback", new ExecutorStatus("FAILED", null, null, null, "health timeout", null, null));
        check(routes.get("app-demo").uri().equals("http://old:8080"), "Failed health check keeps old route");
        check(slots.isEmpty(), "Terminal callbacks release deployment slots");

        seed("release", 6);
        controller.create("Bearer api", job("release", "main"));
        controller.status("release", "Bearer callback", success("http://new:8080"));
        check(routes.get("app-demo").uri().equals("http://new:8080"), "Healthy release replaces production destination");
        check(build("release").path("previousRoute").path("uri").asText().equals("http://old:8080"), "Keep previous route for diagnosis");
        check(json.readTree(stored.get("apps/demo").payload()).path("version").asInt() == 6, "Only release advances active version");
        controller.status("release", "Bearer callback", success("http://stale:8080"));
        check(routes.get("app-demo").uri().equals("http://new:8080"), "Repeated terminal callback must never republish");
        reject(() -> controller.status("release", "Bearer api", success("http://bad:8080")), 401);
        check(!DeploymentTarget.from(job("one", "feature/csv")).routeId().equals(DeploymentTarget.from(job("two", "feature-csv")).routeId()), "Normalized branch names must not collide");
        check(!DeploymentTarget.from(job("reserved", "production")).routeId().equals("app-demo"), "Reserved branch name must not implicitly deploy production");
        check(routes.get("app-demo").order() == 12 && !routes.get("app-demo").auth(), "Maintenance preserves existing route policy");
        callbacksSurviveRestart();
        System.out.println("Lifecycle checks passed: branch isolation, health failure, channel lock, history, replay and callback recovery");
    }

    static void callbacksSurviveRestart() throws Exception {
        var directory = Files.createTempDirectory("aoker-callback-check-");
        var available = new AtomicBoolean(false);
        var received = new ArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/events", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (available.get()) {
                check("Bearer callback".equals(exchange.getRequestHeaders().getFirst("Authorization")), "Callback token");
                received.add(body);
            }
            exchange.sendResponseHeaders(available.get() ? 204 : 503, -1); exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/events";
            var reporter = new CallbackReporter(json, directory.toString(), "callback");
            reporter.report(url, Map.of("message", "first"));
            reporter.report(url, Map.of("message", "second"));
            try (var files = Files.list(directory.resolve("outbox"))) { check(files.count() == 2, "Persist callbacks during outage"); }
            available.set(true);
            new CallbackReporter(json, directory.toString(), "callback").flush();
            check(received.size() == 2 && received.getFirst().contains("first") && received.getLast().contains("second"), "Replay persisted callbacks in order after restart");
            try (var files = Files.list(directory.resolve("outbox"))) { check(files.count() == 0, "Remove only acknowledged callbacks"); }
        } finally {
            server.stop(0);
            try (var files = Files.walk(directory)) { for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file); }
        }
    }

    static void seed(String id, int version) {
        stored.put("builds/" + id, new PlatformRecord("builds", id,
                "{\"id\":\"" + id + "\",\"appId\":\"demo\",\"status\":\"BUILDING\",\"version\":" + version + ",\"baseCommit\":\"baseline\",\"startedAt\":\"2026-12-10T00:00:00Z\",\"logs\":[{\"message\":\"development\"}],\"todos\":[{\"id\":\"regression\",\"status\":\"DONE\"}],\"progress\":[]}"));
    }
    static ObjectNode build(String id) throws Exception { return (ObjectNode) json.readTree(stored.get("builds/" + id).payload()); }
    static ExecutorJob job(String id, String branch) {
        return new ExecutorJob(id, "demo", "Demo", "https://gitee.com/team/demo.git", branch, "a".repeat(40), null,
                ".", "Dockerfile", null, 8080, null, "/healthz", "apps.local", null, null, "alice", Map.of());
    }
    static ExecutorStatus success(String uri) { return new ExecutorStatus("SUCCESS", "image", "container", uri, null, "8080", "a".repeat(40)); }
    interface Invocation { Object invoke(String method, Object[] args) throws Throwable; }
    static <T> T proxy(Class<T> type, Invocation invocation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, a) -> invocation.invoke(m.getName(), a)));
    }
    static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static void reject(Runnable action, int status) {
        try { action.run(); throw new AssertionError("Expected HTTP " + status); }
        catch (ResponseStatusException e) { check(e.getStatusCode().value() == status, "Unexpected response " + e); }
    }
}
