package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/** 交通事件审计行（/observability/traffic/events）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TrafficEventRow {

    private String id;
    private String robotCode;
    private String action;
    private String resourceId;
    /** 审计附加信息（jsonb 镜像，随事件类型变化）。 */
    private Map<String, Object> detail;
    private Long createdAt;
}
