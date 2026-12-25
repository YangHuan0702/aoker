package com.aoker.platform.security;

public final class PlatformTenantContext {
    private static final ThreadLocal<String> TENANT = new ThreadLocal<>();
    private PlatformTenantContext() { }
    public static String current() { return TENANT.get(); }
    public static void set(String tenant) { if (tenant == null || tenant.isBlank()) TENANT.remove(); else TENANT.set(tenant); }
    public static void clear() { TENANT.remove(); }
}
