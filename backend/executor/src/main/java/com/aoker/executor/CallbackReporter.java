package com.aoker.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** Persist callbacks before delivery and replay in order after network failure or restart. */
@Component
public class CallbackReporter {
    private final ObjectMapper json;
    private final Path directory;
    private final String token;
    private final RestClient http;
    private final AtomicLong sequence = new AtomicLong();
    private long retryAfter;

    public CallbackReporter(ObjectMapper json, @Value("${executor.data-dir:/var/lib/aoker-executor}") String dataDir,
                            @Value("${executor.callback-token:}") String token) {
        this.json = json; this.directory = Path.of(dataDir, "outbox"); this.token = token;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000); factory.setReadTimeout(5000);
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    public synchronized void report(String url, Object body) {
        try {
            Files.createDirectories(directory);
            long order = sequence.updateAndGet(previous -> Math.max(previous + 1, System.currentTimeMillis() * 1000));
            String id = "%020d-%s".formatted(order, UUID.randomUUID());
            Path staging = directory.resolve(id + ".tmp");
            Files.writeString(staging, json.writeValueAsString(new Pending(url, json.writeValueAsString(body))));
            Files.move(staging, directory.resolve(id + ".json"), StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) { throw new IllegalStateException("Cannot persist platform callback", e); }
        flush();
    }

    @Scheduled(fixedDelay = 5000)
    public synchronized void flush() {
        if (System.currentTimeMillis() < retryAfter) return;
        if (!Files.isDirectory(directory)) return;
        try (var paths = Files.list(directory)) {
            for (Path file : paths.filter(path -> path.toString().endsWith(".json")).sorted().toList()) {
                Pending pending = json.readValue(Files.readString(file), Pending.class);
                var request = http.post().uri(pending.url()).contentType(MediaType.APPLICATION_JSON).body(pending.body());
                if (!token.isBlank()) request.header("Authorization", "Bearer " + token);
                request.retrieve().toBodilessEntity();
                Files.delete(file);
            }
        } catch (Exception e) {
            retryAfter = System.currentTimeMillis() + 5000;
            System.err.println("Platform callback retained in outbox for retry: " + e.getClass().getSimpleName());
        }
    }

    private record Pending(String url, String body) { }
}
