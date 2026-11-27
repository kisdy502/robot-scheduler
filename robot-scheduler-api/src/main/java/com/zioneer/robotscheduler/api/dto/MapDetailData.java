package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 当前地图完整详情（前端地图渲染数据源；未加载时仅 loaded=false）。 */
@Getter
@Setter
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class MapDetailData {

    private Boolean loaded;
    private String mapName;
    private String version;
    private List<FloorDetail> floors;

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class FloorDetail {
        private String floorId;
        private String name;
        private List<WaypointDetail> waypoints;
        private List<PathDetail> paths;
        private List<ZoneDetail> zones;
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class WaypointDetail {
        private String id;
        private String name;
        private String type;
        private double x;
        private double y;
        private double theta;
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class PathDetail {
        private String id;
        private String from;
        private String to;
        private List<String> waypoints;
        private boolean bidirectional;
        private Double maxSpeed;
        private List<SegmentDetail> segments;
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class SegmentDetail {
        private int seq;
        private String from;
        private String to;
        private String segmentType;
        private double[][] controlPoints;
        private boolean backUp;
        private boolean reverse;
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class ZoneDetail {
        private String id;
        private String name;
        private String type;
        private Double maxSpeed;
        private double[][] vertices;
    }
}
