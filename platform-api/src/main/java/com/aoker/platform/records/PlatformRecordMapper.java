package com.aoker.platform.records;

import org.apache.ibatis.annotations.*;
import java.util.List;
import com.aoker.platform.security.PlatformTenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

@Mapper
public interface PlatformRecordMapper {
    ObjectMapper TENANT_JSON = new ObjectMapper();

    @Select("SELECT resource, id, payload::text AS payload FROM platform_record WHERE resource=#{resource} "
            + "AND (CAST(#{tenantId} AS text) IS NULL OR COALESCE(payload->>'tenantId','default')=CAST(#{tenantId} AS text)) "
            + "ORDER BY CASE WHEN resource='builds' THEN payload->>'startedAt' END DESC NULLS LAST, id")
    List<PlatformRecord> findAllRaw(@Param("resource") String resource, @Param("tenantId") String tenantId);
    default List<PlatformRecord> findAll(String resource) { return findAllRaw(resource, PlatformTenantContext.current()); }

    @Select("SELECT resource, id, payload::text AS payload FROM platform_record WHERE resource=#{resource} "
            + "AND (CAST(#{tenantId} AS text) IS NULL OR COALESCE(payload->>'tenantId','default')=CAST(#{tenantId} AS text)) "
            + "AND (CAST(#{systemId} AS text) IS NULL OR payload->>'systemId'=#{systemId}) "
            + "AND (CAST(#{appId} AS text) IS NULL OR CASE WHEN resource='apps' THEN id ELSE payload->>'appId' END=#{appId}) "
            + "ORDER BY CASE WHEN resource='builds' THEN payload->>'startedAt' END DESC NULLS LAST, id")
    List<PlatformRecord> findScopedRaw(@Param("resource") String resource, @Param("systemId") String systemId,
                                    @Param("appId") String appId, @Param("tenantId") String tenantId);
    default List<PlatformRecord> findScoped(String resource, String systemId, String appId) {
        return findScopedRaw(resource, systemId, appId, PlatformTenantContext.current());
    }

    // Serialize component registration and publication within a system, including its first app.
    @Select("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(COALESCE(#{tenantId},'default') || ':' || #{systemId}, 0))")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    int lockSystem(@Param("systemId") String systemId, @Param("tenantId") String tenantId);
    default int lockSystem(String systemId) { return lockSystem(systemId, PlatformTenantContext.current()); }

    @Insert("INSERT INTO platform_record(resource,id,payload) VALUES(#{resource},#{id},CAST(#{payload} AS jsonb)) ON CONFLICT(resource,id) DO NOTHING")
    int insertRaw(PlatformRecord record);
    default int insert(PlatformRecord record) { return insertRaw(withTenant(record)); }

    @Select("SELECT resource, id, payload::text AS payload FROM platform_record WHERE resource=#{resource} AND id=#{id} "
            + "AND (CAST(#{tenantId} AS text) IS NULL OR COALESCE(payload->>'tenantId','default')=CAST(#{tenantId} AS text))")
    PlatformRecord findOneRaw(@Param("resource") String resource, @Param("id") String id, @Param("tenantId") String tenantId);
    default PlatformRecord findOne(String resource, String id) {
        return findOneRaw(resource, id, PlatformTenantContext.current());
    }

    @Select("SELECT resource, id, payload::text AS payload FROM platform_record WHERE resource=#{resource} AND id=#{id} "
            + "AND (CAST(#{tenantId} AS text) IS NULL OR COALESCE(payload->>'tenantId','default')=CAST(#{tenantId} AS text)) FOR UPDATE")
    PlatformRecord lockOneRaw(@Param("resource") String resource, @Param("id") String id, @Param("tenantId") String tenantId);
    default PlatformRecord lockOne(String resource, String id) {
        return lockOneRaw(resource, id, PlatformTenantContext.current());
    }

    @Insert("INSERT INTO platform_record(resource,id,payload) VALUES(#{record.resource},#{record.id},CAST(#{record.payload} AS jsonb)) ON CONFLICT(resource,id) DO UPDATE SET payload=EXCLUDED.payload,updated_at=now() WHERE (CAST(#{tenantId} AS text) IS NULL OR COALESCE(platform_record.payload->>'tenantId','default')=CAST(#{tenantId} AS text))")
    int upsertRaw(@Param("record") PlatformRecord record, @Param("tenantId") String tenantId);
    default int upsert(PlatformRecord record) {
        PlatformRecord existing = findOneRaw(record.resource(), record.id(), PlatformTenantContext.current());
        if (existing == null && PlatformTenantContext.current() != null
                && findOneRaw(record.resource(), record.id(), null) != null)
            throw new SecurityException("Tenant record is not accessible");
        return upsertRaw(withTenant(record), PlatformTenantContext.current());
    }

    @Delete("DELETE FROM platform_record WHERE resource=#{resource} AND id=#{id} AND (CAST(#{tenantId} AS text) IS NULL OR COALESCE(payload->>'tenantId','default')=CAST(#{tenantId} AS text))")
    int deleteOneRaw(@Param("resource") String resource, @Param("id") String id, @Param("tenantId") String tenantId);
    default int deleteOne(String resource, String id) {
        if (findOne(resource, id) == null) return 0;
        return deleteOneRaw(resource, id, PlatformTenantContext.current());
    }

    private boolean tenantVisible(PlatformRecord row) {
        String tenant = PlatformTenantContext.current();
        if (tenant == null) return true;
        try {
            var payload = TENANT_JSON.readTree(row.payload());
            String owner = payload.path("tenantId").asText("default");
            return tenant.equals(owner);
        } catch (Exception e) { return false; }
    }

    private PlatformRecord withTenant(PlatformRecord row) {
        String tenant = PlatformTenantContext.current();
        if (tenant == null) return row;
        try {
            ObjectNode payload = (ObjectNode) TENANT_JSON.readTree(row.payload());
            if (!payload.has("tenantId")) payload.put("tenantId", tenant);
            else if (!tenant.equals(payload.path("tenantId").asText())) throw new SecurityException("Tenant ID cannot be changed");
            return new PlatformRecord(row.resource(), row.id(), payload.toString());
        } catch (SecurityException e) { throw e; }
        catch (Exception e) { throw new IllegalArgumentException("Invalid tenant record payload", e); }
    }

    @Select("SELECT reserved_tokens FROM ai_app_usage WHERE app_id=#{appId} AND usage_day=#{day}")
    Long appTokens(@Param("appId") String appId, @Param("day") java.time.LocalDate day);

    @Insert("INSERT INTO ai_app_usage(app_id,usage_day,reserved_tokens) VALUES(#{appId},#{day},#{tokens}) "
            + "ON CONFLICT(app_id,usage_day) DO UPDATE SET reserved_tokens=ai_app_usage.reserved_tokens+EXCLUDED.reserved_tokens,updated_at=now() "
            + "WHERE ai_app_usage.reserved_tokens+EXCLUDED.reserved_tokens<=#{limit}")
    int reserveAppTokens(@Param("appId") String appId, @Param("day") java.time.LocalDate day,
                         @Param("tokens") long tokens, @Param("limit") long limit);

    @Update("UPDATE ai_app_usage SET reserved_tokens=LEAST(#{limit},GREATEST(0,reserved_tokens-#{reserved}+#{actual})),updated_at=now() "
            + "WHERE app_id=#{appId} AND usage_day=#{day}")
    int settleAppTokens(@Param("appId") String appId, @Param("day") java.time.LocalDate day,
                        @Param("reserved") long reserved, @Param("actual") long actual, @Param("limit") long limit);

    @Update("UPDATE platform_record SET payload=payload || CAST(#{patch} AS jsonb),updated_at=now() WHERE resource=#{resource} AND id=#{id} "
            + "AND (CAST(#{tenantId} AS text) IS NULL OR COALESCE(payload->>'tenantId','default')=CAST(#{tenantId} AS text))")
    int patchRaw(@Param("resource") String resource, @Param("id") String id, @Param("patch") String patch,
                 @Param("tenantId") String tenantId);
    default int patch(String resource, String id, String patch) {
        PlatformRecord existing = findOne(resource, id);
        if (existing == null) return 0;
        try {
            var updates = TENANT_JSON.readTree(patch);
            if (updates.has("tenantId") && !java.util.Objects.equals(PlatformTenantContext.current(), updates.path("tenantId").asText()))
                throw new SecurityException("Tenant ID cannot be changed");
        } catch (SecurityException e) { throw e; }
        catch (Exception e) { throw new IllegalArgumentException("Invalid patch", e); }
        if (PlatformTenantContext.current() != null && !"audit".equals(resource)) {
            try {
                ObjectNode enriched = (ObjectNode) TENANT_JSON.readTree(patch);
                enriched.put("tenantId", PlatformTenantContext.current());
                patch = enriched.toString();
            } catch (Exception e) { throw new IllegalArgumentException("Invalid patch", e); }
        }
        return patchRaw(resource, id, patch, PlatformTenantContext.current());
    }
}
