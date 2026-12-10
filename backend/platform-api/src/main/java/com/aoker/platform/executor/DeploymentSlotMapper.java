package com.aoker.platform.executor;

import org.apache.ibatis.annotations.*;

@Mapper
public interface DeploymentSlotMapper {
    @Insert("INSERT INTO executor_deployment_slot(route_id,build_id) VALUES(#{routeId},#{buildId}) ON CONFLICT DO NOTHING")
    int claim(@Param("routeId") String routeId, @Param("buildId") String buildId);

    @Delete("DELETE FROM executor_deployment_slot WHERE build_id=#{buildId}")
    int release(@Param("buildId") String buildId);
}
