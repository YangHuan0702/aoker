package com.aoker.platform.gateway;

import org.apache.ibatis.annotations.*;
import java.util.List;

@Mapper
public interface GatewayRouteMapper {
    @Select("SELECT id, host, path, uri, route_order AS \"order\", auth, enabled, rate_limit AS rate, retries, circuit_breaker AS circuitBreaker, status, owner, strip_prefix AS stripPrefix FROM gateway_route ORDER BY route_order, id")
    List<GatewayRoute> findAll();
    @Select("SELECT id, host, path, uri, route_order AS \"order\", auth, enabled, rate_limit AS rate, retries, circuit_breaker AS circuitBreaker, status, owner, strip_prefix AS stripPrefix FROM gateway_route WHERE id=#{id}")
    GatewayRoute findById(@Param("id") String id);
    @Insert("INSERT INTO gateway_route(id,host,path,uri,route_order,auth,enabled,rate_limit,retries,circuit_breaker,status,owner,strip_prefix) VALUES(#{id},#{host},#{path},#{uri},#{order},#{auth},#{enabled},#{rate},#{retries},#{circuitBreaker},#{status},#{owner},#{stripPrefix}) ON CONFLICT(id) DO UPDATE SET host=EXCLUDED.host,path=EXCLUDED.path,uri=EXCLUDED.uri,route_order=EXCLUDED.route_order,auth=EXCLUDED.auth,enabled=EXCLUDED.enabled,rate_limit=EXCLUDED.rate_limit,retries=EXCLUDED.retries,circuit_breaker=EXCLUDED.circuit_breaker,status='DRAFT',owner=EXCLUDED.owner,strip_prefix=EXCLUDED.strip_prefix")
    int save(GatewayRoute route);
    @Insert("INSERT INTO gateway_route(id,host,path,uri,route_order,auth,enabled,rate_limit,retries,circuit_breaker,status,owner,strip_prefix) VALUES(#{id},#{host},#{path},#{uri},#{order},#{auth},#{enabled},#{rate},#{retries},#{circuitBreaker},'PUBLISHED',#{owner},#{stripPrefix}) ON CONFLICT(id) DO UPDATE SET host=EXCLUDED.host,path=EXCLUDED.path,uri=EXCLUDED.uri,route_order=EXCLUDED.route_order,auth=EXCLUDED.auth,enabled=EXCLUDED.enabled,rate_limit=EXCLUDED.rate_limit,retries=EXCLUDED.retries,circuit_breaker=EXCLUDED.circuit_breaker,status='PUBLISHED',owner=EXCLUDED.owner,strip_prefix=EXCLUDED.strip_prefix")
    int publishDeployment(GatewayRoute route);
    @Update("UPDATE gateway_route SET status='PUBLISHED' WHERE status='DRAFT'") int publishAll();
    @Update("UPDATE gateway_route SET status='PUBLISHED' WHERE id=#{id} AND enabled=true") int publishOne(@Param("id") String id);
}
