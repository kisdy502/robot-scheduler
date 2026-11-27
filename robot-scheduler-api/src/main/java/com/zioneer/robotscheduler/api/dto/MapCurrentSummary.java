package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 当前激活地图摘要（未加载时仅序列化 loaded=false，对齐旧行为）。 */
@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class MapCurrentSummary {

    private Boolean loaded;
    private String mapName;
    private String version;
    private String coordinateSystem;
    private List<FloorSummary> floors;
    private Integer interFloorConnections;
    private String activeFloorId;
    private Long loadedAt;
    private Integer graphEdges;

    /** 楼层概要行。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class FloorSummary {
        private String floorId;
        private String name;
        private double elevation;
        private int waypoints;
        private int paths;
        private int zones;
    }
}
