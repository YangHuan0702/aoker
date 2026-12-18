package com.aoker.platform.records;

import org.apache.ibatis.annotations.*;
import java.util.List;

@Mapper
public interface PlatformRecordMapper {
    @Select("SELECT resource, id, payload::text AS payload FROM platform_record WHERE resource=#{resource} ORDER BY CASE WHEN resource='builds' THEN payload->>'startedAt' END DESC NULLS LAST, id")
    List<PlatformRecord> findAll(@Param("resource") String resource);

    @Select("SELECT resource, id, payload::text AS payload FROM platform_record WHERE resource=#{resource} "
            + "AND (CAST(#{systemId} AS text) IS NULL OR payload->>'systemId'=#{systemId}) "
            + "AND (CAST(#{appId} AS text) IS NULL OR CASE WHEN resource='apps' THEN id ELSE payload->>'appId' END=#{appId}) "
            + "ORDER BY CASE WHEN resource='builds' THEN payload->>'startedAt' END DESC NULLS LAST, id")
    List<PlatformRecord> findScoped(@Param("resource") String resource, @Param("systemId") String systemId,
                                    @Param("appId") String appId);

    // Serialize component registration and publication within a system, including its first app.
    @Select("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(#{systemId}, 0))")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    int lockSystem(@Param("systemId") String systemId);

    @Insert("INSERT INTO platform_record(resource,id,payload) VALUES(#{resource},#{id},CAST(#{payload} AS jsonb)) ON CONFLICT(resource,id) DO NOTHING")
    int insert(PlatformRecord record);

    @Select("SELECT resource, id, payload::text AS payload FROM platform_record WHERE resource=#{resource} AND id=#{id}")
    PlatformRecord findOne(@Param("resource") String resource, @Param("id") String id);

    @Select("SELECT resource, id, payload::text AS payload FROM platform_record WHERE resource=#{resource} AND id=#{id} FOR UPDATE")
    PlatformRecord lockOne(@Param("resource") String resource, @Param("id") String id);

    @Insert("INSERT INTO platform_record(resource,id,payload) VALUES(#{resource},#{id},CAST(#{payload} AS jsonb)) ON CONFLICT(resource,id) DO UPDATE SET payload=EXCLUDED.payload,updated_at=now()")
    int upsert(PlatformRecord record);

    @Update("UPDATE platform_record SET payload=payload || CAST(#{patch} AS jsonb),updated_at=now() WHERE resource=#{resource} AND id=#{id}")
    int patch(@Param("resource") String resource, @Param("id") String id, @Param("patch") String patch);
}
