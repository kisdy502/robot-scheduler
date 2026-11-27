package com.zioneer.robotscheduler.api.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/** 外部动作回执镜像行（/observability/activities）；result_report 为 RMS 载荷镜像（jsonb）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ExternalActivityRow {

    private String id;
    private String robotCode;
    private String bodyTaskId;
    private String actionType;
    /** 3=成功（业务结果在 result_report）；非 3 看 failure_msg。 */
    private Integer actionStatus;
    private Map<String, Object> resultReport;
    private String failureMsg;
    private Long robotReportedMs;
    private Long createdAt;
}
