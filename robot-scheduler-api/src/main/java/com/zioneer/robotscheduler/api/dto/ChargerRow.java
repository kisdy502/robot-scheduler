package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 充电桩行（/observability/chargers）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ChargerRow {

    private String chargerId;
    private String name;
    private String waypoint;
    private String rmfLevel;
    private String resourceType;
    private int status;
    private String occupiedBy;
    private boolean enabled;
    private long updatedAt;
}
