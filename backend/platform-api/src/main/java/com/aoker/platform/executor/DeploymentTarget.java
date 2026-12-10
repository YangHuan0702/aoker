package com.aoker.platform.executor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Stable channel identity; branches that normalize to the same slug remain distinct. */
public record DeploymentTarget(String name, String routeId, String path) {
    public static DeploymentTarget from(ExecutorJob job) {
        String name = job.deploymentName() == null || job.deploymentName().isBlank()
                ? ("main".equals(job.effectiveBranch()) ? "production" : "production".equals(job.effectiveBranch()) ? "branch-production" : job.effectiveBranch()) : job.deploymentName();
        String slug = name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
        if (slug.isBlank()) throw new IllegalArgumentException("Invalid deploymentName");
        boolean production = "production".equals(name);
        if (!production) {
            try {
                String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8))).substring(0, 8);
                slug = slug.substring(0, Math.min(48, slug.length())) + "-" + hash;
            } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }
        String id = job.routeId() != null ? job.routeId() : "app-" + job.appId() + (production ? "" : "-" + slug);
        if (id.length() > 120) throw new IllegalArgumentException("routeId exceeds 120 characters; specify a shorter routeId");
        String path = job.gatewayPath() == null || job.gatewayPath().isBlank()
                ? (production ? "/" + job.appId() : "/preview/" + job.appId() + "/" + slug) : job.gatewayPath();
        return new DeploymentTarget(name, id, path);
    }
}
