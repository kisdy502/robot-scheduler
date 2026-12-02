package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** POST /api/v1/maps/switch-request 受理回执（202）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class MapSwitchAcceptData {
    private String switchId;
    private String mapName;
    private String version;
}
