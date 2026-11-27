package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 任务状态查询响应 data（task_id / rmf_task_id / tasks-status 两端点共用）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TaskStatusData {

    private String taskId;
    private String businessTaskId;
    private String schedulerRequestId;
    private String rmfTaskId;
    private String robotCode;
    /** 自动分配评分明细（有自动分配事件时才有该键）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Object assignmentTrace;
    /** 自动分配一句话摘要（有自动分配事件时才有该键）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String assignmentSummary;
    private String taskStatus;
    private String dispatchStatus;
    private boolean rmfResponseReceived;
    private boolean taskStateReceived;
    private boolean executionFinal;
    private String message;
    private RawStatusData raw;
    private long updatedAt;

    /** raw 镜像：内核状态、RMS 受理回执、取消回执（占位）。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class RawStatusData {
        private TaskStateData taskState;
        private Object rmfResponse;
        private Object cancelResponse;
    }
}
