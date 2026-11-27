package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 外部作业状态（external-operations/start|finish、robot-use.external_operation）数据结构。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ExternalOperationData {

    private String robotCode;
    private String taskflowId;
    private String operationId;
    private String state;
    private long startedAt;
    private Long finishedAt;
}
