package com.aoker.executor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class DockerExecutionService {
    private static final Pattern APP_ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private final CallbackReporter reporter;
    private final String dockerHost;
    private final String serviceHost;
    private final String dataDir;
    private final int defaultPort;

    public DockerExecutionService(@Value("${executor.docker-host:host.docker.internal}") String dockerHost,
                                  @Value("${executor.service-host:host.docker.internal}") String serviceHost,
                                  @Value("${executor.data-dir:/var/lib/aoker-executor}") String dataDir,
                                  CallbackReporter reporter,
                                  @Value("${executor.default-container-port:8080}") int defaultPort) {
        this.dockerHost = dockerHost;
        this.serviceHost = serviceHost;
        this.dataDir = dataDir;
        this.reporter = reporter;
        this.defaultPort = defaultPort;
    }

    public void execute(ExecutionRequest request) {
        String step = "source-clone";
        String image = "";
        String name = "";
        String resolvedCommit = null;
        int hostPort = request.hostPort() == null ? 0 : request.hostPort();
        Path work = null;
        try {
            validate(request);
            image = safeImage(request);
            name = "aoker-" + safeId(request.appId()) + "-" + safeId(request.buildId());
            Files.createDirectories(Path.of(dataDir));
            work = Files.createTempDirectory(Path.of(dataDir), "build-");
            emit(request, step, "INFO", "克隆仓库 " + request.repositoryUrl() + "，分支 " + defaulted(request.branch(), "main"));
            run(request, work, List.of("git", "clone", "--depth", "1", "--branch", defaulted(request.branch(), "main"), request.repositoryUrl(), work.resolve("repo").toString()), null);
            Path repo = work.resolve("repo").toRealPath();
            if (request.commit() != null && !request.commit().isBlank()) {
                step = "source-checkout";
                run(request, work, List.of("git", "-C", repo.toString(), "fetch", "--depth", "1", "origin", request.commit()), null);
                run(request, work, List.of("git", "-C", repo.toString(), "checkout", "--detach", "FETCH_HEAD"), null);
            }
            resolvedCommit = run(request, work, List.of("git", "-C", repo.toString(), "rev-parse", "HEAD"), null).trim();
            if (request.commit() != null && !resolvedCommit.startsWith(request.commit().toLowerCase(java.util.Locale.ROOT))) throw new IllegalStateException("Checked out commit does not match requested SHA");
            emit(request, "source-checkout", "INFO", "已固定版本：" + resolvedCommit + "；分支 " + defaulted(request.branch(), "main"));
            Path context = repo.resolve(defaulted(request.projectPath(), ".")).toRealPath();
            if (!context.startsWith(repo) || !Files.isDirectory(context)) throw new IllegalArgumentException("projectPath must point to a directory inside the repository");
            Path dockerfile = context.resolve(defaulted(request.dockerfile(), "Dockerfile")).toRealPath();
            if (!dockerfile.startsWith(context) || !Files.isRegularFile(dockerfile)) throw new IllegalArgumentException("Dockerfile must be inside projectPath");
            step = "docker-build";
            emit(request, step, "INFO", "开始构建镜像 " + image);
            List<String> build = List.of("docker", "build", "--pull", "--tag", image, "--file", dockerfile.toString(), context.toString());
            run(request, work, build, null);
            step = "docker-deploy";
            emit(request, step, "INFO", "启动容器 " + name + "，端口 " + hostPort + " -> " + effectivePort(request));
            run(request, work, List.of("docker", "rm", "--force", name), null, true);
            List<String> deploy = new ArrayList<>(List.of("docker", "run", "--detach", "--name", name, "--restart", "unless-stopped",
                    "--memory", "512m", "--cpus", "1", "--pids-limit", "256", "--security-opt", "no-new-privileges", "--cap-drop", "ALL",
                    "--publish", "0.0.0.0:" + (hostPort == 0 ? "" : hostPort) + ":" + effectivePort(request), "--label", "aoker.build=" + safeId(request.buildId())));
            if (request.environment() != null) for (Map.Entry<String, String> env : request.environment().entrySet()) {
                if (!ENV_NAME.matcher(env.getKey()).matches()) throw new IllegalArgumentException("Invalid environment variable name: " + env.getKey());
                deploy.add("--env"); deploy.add(env.getKey() + "=" + env.getValue());
            }
            deploy.add(image);
            run(request, work, deploy, null);
            String binding = run(request, work, List.of("docker", "port", name, effectivePort(request) + "/tcp"), null).trim();
            hostPort = Integer.parseInt(binding.substring(binding.lastIndexOf(':') + 1));
            step = "docker-healthcheck";
            awaitHealthy(request, hostPort);
            String uri = "http://" + serviceHost + ":" + hostPort;
            run(request, work, List.of("docker", "logs", "--tail", "200", name), null, true);
            emit(request, "docker-healthcheck", "SUCCESS", "容器健康检查通过，服务地址 " + uri);
            sendStatus(request, new ExecutionStatus("SUCCESS", image, name, uri, null, Integer.toString(hostPort), resolvedCommit));
        } catch (Exception e) {
            if (!name.isBlank()) {
                try { if (work != null) run(request, work, List.of("docker", "logs", "--tail", "200", name), null, true); }
                catch (Exception ignored) { }
                try { new ProcessBuilder("docker", "rm", "--force", name).start().waitFor(); }
                catch (Exception ignored) { }
            }
            emitQuietly(request, step, "ERROR", "执行失败：" + redact(request, e.getMessage()));
            sendStatus(request, new ExecutionStatus("FAILED", image, name, null, redact(request, e.getMessage()), Integer.toString(hostPort), resolvedCommit));
        } finally {
            if (work != null) deleteTree(work);
        }
    }

    private String run(ExecutionRequest request, Path directory, List<String> command, Map<String, String> environment) throws Exception { return run(request, directory, command, environment, false); }
    private String run(ExecutionRequest request, Path directory, List<String> command, Map<String, String> environment, boolean allowFailure) throws Exception {
        long start = System.nanoTime();
        String step = currentStep(command);
        emit(request, step, "INFO", "开始执行 " + command.getFirst() + " " + (command.contains("-C") ? "Git 操作" : command.get(1)), "RUNNING", null, null);
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true);
        if (environment != null) builder.environment().putAll(environment);
        Process process = builder.start();
        var lastLine = new java.util.concurrent.atomic.AtomicReference<>("");
        CompletableFuture<Void> output = CompletableFuture.runAsync(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) { lastLine.set(line); emit(request, step, "INFO", line); }
            } catch (Exception e) { throw new java.util.concurrent.CompletionException(e); }
        });
        if (!process.waitFor(30, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new IllegalStateException("命令执行超时（30 分钟）");
        }
        output.get();
        int exit = process.exitValue();
        emit(request, step, exit == 0 || allowFailure ? "INFO" : "ERROR", "命令完成，退出码 " + exit,
                exit == 0 || allowFailure ? "SUCCESS" : "FAILED", exit, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        if (exit != 0 && !allowFailure) throw new IllegalStateException("命令退出码 " + exit + "：" + String.join(" ", command.subList(0, Math.min(command.size(), 4))));
        return lastLine.get();
    }
    private String currentStep(List<String> command) {
        if (command.contains("build")) return "docker-build";
        if (command.contains("fetch") || command.contains("checkout") || command.contains("rev-parse")) return "source-checkout";
        if (command.contains("clone")) return "source-clone";
        if (command.contains("logs")) return "container-logs";
        return "docker-deploy";
    }
    private void awaitHealthy(ExecutionRequest request, int port) throws Exception {
        String path = defaulted(request.healthPath(), "/healthz");
        if (!path.startsWith("/") || path.startsWith("//")) throw new IllegalArgumentException("healthPath must be an absolute path");
        URL url = new URL("http://" + dockerHost + ":" + port + path);
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(1500); connection.setReadTimeout(1500); connection.setRequestMethod("GET");
                int code = connection.getResponseCode(); connection.disconnect();
                if (code >= 200 && code < 400) return;
                emit(request, "docker-healthcheck", "INFO", "健康检查返回 HTTP " + code + "，继续等待");
            } catch (Exception e) { emit(request, "docker-healthcheck", "INFO", "等待服务就绪：" + e.getMessage()); }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("健康检查超时：" + url);
    }
    private void emit(ExecutionRequest request, String step, String level, String message) {
        emit(request, step, "SUCCESS".equals(level) ? "INFO" : level, message,
                "SUCCESS".equals(level) ? "SUCCESS" : "ERROR".equals(level) ? "FAILED" : null, null, null);
    }
    private void emit(ExecutionRequest request, String step, String level, String message, String stageStatus, Integer exitCode, Long durationMs) {
        message = redact(request, message);
        reporter.report(request.callbackUrl() + "/" + request.buildId() + "/events", new ExecutionEvent(step, level, message,
                Instant.now().toString(), java.util.UUID.randomUUID().toString(), stageStatus, exitCode, durationMs));
    }
    private String redact(ExecutionRequest request, String message) {
        if (message == null) return "Unknown execution error";
        if (request.environment() != null) for (String value : request.environment().values())
            if (value != null && !value.isEmpty()) message = message.replace(value, "[REDACTED]");
        return message;
    }
    private void emitQuietly(ExecutionRequest request, String step, String level, String message) {
        try { emit(request, step, level, message); } catch (Exception e) { System.err.println("Failed to persist execution error: " + e.getClass().getSimpleName()); }
    }
    private void sendStatus(ExecutionRequest request, ExecutionStatus status) {
        reporter.report(request.callbackUrl() + "/" + request.buildId() + "/status", status);
    }
    private int effectivePort(ExecutionRequest r) { return r.containerPort() == null ? defaultPort : r.containerPort(); }
    private String safeImage(ExecutionRequest r) { String tag = defaulted(r.imageName(), "aoker/" + safeId(r.appId()) + ":" + safeId(r.buildId())); if (!tag.matches("[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,180}")) throw new IllegalArgumentException("Invalid imageName"); return tag; }
    private String safeId(String id) { if (id == null || !APP_ID.matcher(id).matches()) throw new IllegalArgumentException("Invalid appId/buildId"); return id; }
    private String defaulted(String s, String fallback) { return s == null || s.isBlank() ? fallback : s; }
    private void validate(ExecutionRequest r) {
        safeId(r.appId()); safeId(r.buildId());
        if (r.branch() != null && !r.branch().matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,199}")) throw new IllegalArgumentException("Invalid branch");
        if (r.commit() == null || !r.commit().matches("(?:[A-Fa-f0-9]{40}|[A-Fa-f0-9]{64})")) throw new IllegalArgumentException("Invalid commit SHA");
        if (r.repositoryUrl() == null || !r.repositoryUrl().matches("https://(www\\.)?gitee\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:\\.git)?/?")) throw new IllegalArgumentException("Only HTTPS Gitee repositories are allowed");
        if (effectivePort(r) < 1 || effectivePort(r) > 65535) throw new IllegalArgumentException("Invalid containerPort");
        if (r.hostPort() != null && (r.hostPort() < 1024 || r.hostPort() > 65535)) throw new IllegalArgumentException("hostPort must be between 1024 and 65535");
        if (r.healthPath() != null && (!r.healthPath().startsWith("/") || r.healthPath().startsWith("//"))) throw new IllegalArgumentException("Invalid healthPath");
        if (r.callbackUrl() == null || !r.callbackUrl().startsWith("http://") && !r.callbackUrl().startsWith("https://")) throw new IllegalArgumentException("Invalid callbackUrl");
    }
    private void deleteTree(Path root) { try (Stream<Path> paths = Files.walk(root)) { paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } }); } catch (Exception ignored) { } }
}
