package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 机器人事件日志行（/observability/robot-events，K8s 式聚合）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class RobotEventRow {

    private String id;
    private String robotCode;
    private String eventType;
    private String reason;
    private String severity;
    private String oldValue;
    private String newValue;
    private String message;
    private long count;
    private Long firstAt;
    private Long lastAt;
}
