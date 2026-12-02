package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** GET /api/v1/maps/switch-request/{id} 进度查询。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class MapSwitchStatusData {
    private String switchId;
    private String phase;
    private String message;
    private Long acceptedAt;
    private Long updatedAt;
    private List<String> blockingRobots;
}
