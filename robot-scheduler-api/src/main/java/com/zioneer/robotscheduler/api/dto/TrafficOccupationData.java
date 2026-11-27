package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.zioneer.robotscheduler.core.traffic.TrafficRegistry;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;
import java.util.Set;

/** 交通占用实时快照（/observability/traffic/occupation）；by_robot 键为机器人编码，值为已定型占用明细。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TrafficOccupationData {

    private Set<String> occupiedSegments;
    private Set<String> occupiedWaypoints;
    private Map<String, TrafficRegistry.OccupiedResources> byRobot;
}
