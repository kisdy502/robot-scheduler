package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 地图点位行（/maps/current/waypoints）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class MapWaypointRow {

    private String id;
    private String name;
    private String floorId;
    private double x;
    private double y;
    private double theta;
    private String type;
}
