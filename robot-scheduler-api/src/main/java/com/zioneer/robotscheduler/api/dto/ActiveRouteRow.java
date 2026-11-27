package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 活动路线行（/observability/routes，可视化数据源）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ActiveRouteRow {

    private String robotCode;
    private String taskId;
    private String floorId;
    private int progress;
    private int total;
    private List<RoutePoint> waypoints;
    private long updatedAt;

    /** 途经点。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class RoutePoint {
        private String id;
        private Double x;
        private Double y;
    }
}
