package com.aoker.platform.gateway;

import org.apache.ibatis.annotations.*;
import java.util.List;
import com.aoker.platform.security.PlatformTenantContext;

@Mapper
public interface GatewayRouteMapper {
    @Select("SELECT id, host, path, uri, route_order AS \"order\", auth, enabled, rate_limit AS rate, retries, circuit_breaker AS circuitBreaker, status, owner, strip_prefix AS stripPrefix, tenant_id AS tenantId FROM gateway_route ORDER BY route_order, id")
    List<GatewayRoute> findAll();
    @Select("SELECT id, host, path, uri, route_order AS \"order\", auth, enabled, rate_limit AS rate, retries, circuit_breaker AS circuitBreaker, status, owner, strip_prefix AS stripPrefix, tenant_id AS tenantId FROM gateway_route WHERE CAST(#{tenantId} AS text) IS NULL OR tenant_id=CAST(#{tenantId} AS text) ORDER BY route_order, id")
    List<GatewayRoute> findAllRaw(@Param("tenantId") String tenantId);
    default List<GatewayRoute> findTenantRoutes() { return findAllRaw(PlatformTenantContext.current()); }
    @Select("SELECT id, host, path, uri, route_order AS \"order\", auth, enabled, rate_limit AS rate, retries, circuit_breaker AS circuitBreaker, status, owner, strip_prefix AS stripPrefix, tenant_id AS tenantId FROM gateway_route WHERE id=#{id}")
    GatewayRoute findById(@Param("id") String id);
    @Select("SELECT id, host, path, uri, route_order AS \"order\", auth, enabled, rate_limit AS rate, retries, circuit_breaker AS circuitBreaker, status, owner, strip_prefix AS stripPrefix, tenant_id AS tenantId FROM gateway_route WHERE id=#{id} AND (CAST(#{tenantId} AS text) IS NULL OR tenant_id=CAST(#{tenantId} AS text))")
    GatewayRoute findByIdRaw(@Param("id") String id, @Param("tenantId") String tenantId);
    default GatewayRoute findTenantRoute(String id) { return findByIdRaw(id, PlatformTenantContext.current()); }
    @Insert("INSERT INTO gateway_route(id,host,path,uri,route_order,auth,enabled,rate_limit,retries,circuit_breaker,status,owner,strip_prefix,tenant_id) VALUES(#{id},#{host},#{path},#{uri},#{order},#{auth},#{enabled},#{rate},#{retries},#{circuitBreaker},#{status},#{owner},#{stripPrefix},#{tenantId}) ON CONFLICT(id) DO UPDATE SET host=EXCLUDED.host,path=EXCLUDED.path,uri=EXCLUDED.uri,route_order=EXCLUDED.route_order,auth=EXCLUDED.auth,enabled=EXCLUDED.enabled,rate_limit=EXCLUDED.rate_limit,retries=EXCLUDED.retries,circuit_breaker=EXCLUDED.circuit_breaker,status='DRAFT',owner=EXCLUDED.owner,strip_prefix=EXCLUDED.strip_prefix WHERE (CAST(#{tenantId} AS text) IS NULL OR gateway_route.tenant_id=CAST(#{tenantId} AS text))")
    int save(GatewayRoute route);
    @Insert("INSERT INTO gateway_route(id,host,path,uri,route_order,auth,enabled,rate_limit,retries,circuit_breaker,status,owner,strip_prefix,tenant_id) VALUES(#{id},#{host},#{path},#{uri},#{order},#{auth},#{enabled},#{rate},#{retries},#{circuitBreaker},'PUBLISHED',#{owner},#{stripPrefix},#{tenantId}) ON CONFLICT(id) DO UPDATE SET host=EXCLUDED.host,path=EXCLUDED.path,uri=EXCLUDED.uri,route_order=EXCLUDED.route_order,auth=EXCLUDED.auth,enabled=EXCLUDED.enabled,rate_limit=EXCLUDED.rate_limit,retries=EXCLUDED.retries,circuit_breaker=EXCLUDED.circuit_breaker,status='PUBLISHED',owner=EXCLUDED.owner,strip_prefix=EXCLUDED.strip_prefix WHERE gateway_route.tenant_id=EXCLUDED.tenant_id")
    int publishDeployment(GatewayRoute route);
    @Update("UPDATE gateway_route SET status='PUBLISHED' WHERE status='DRAFT' AND (CAST(#{tenantId} AS text) IS NULL OR tenant_id=CAST(#{tenantId} AS text))") int publishAllRaw(@Param("tenantId") String tenantId);
    default int publishTenantRoutes() { return publishAllRaw(PlatformTenantContext.current()); }
    @Update("UPDATE gateway_route SET status='PUBLISHED' WHERE status='DRAFT'") int publishAll();
    @Update("UPDATE gateway_route SET status='PUBLISHED' WHERE id=#{id} AND enabled=true AND (CAST(#{tenantId} AS text) IS NULL OR tenant_id=CAST(#{tenantId} AS text))") int publishOneRaw(@Param("id") String id, @Param("tenantId") String tenantId);
    default int publishTenantRoute(String id) { return publishOneRaw(id, PlatformTenantContext.current()); }
    @Update("UPDATE gateway_route SET status='PUBLISHED' WHERE id=#{id} AND enabled=true") int publishOne(@Param("id") String id);
}
