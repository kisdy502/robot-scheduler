package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** goto-place / dispatch_task 响应 data（旧栈 build_dispatch_task_data 八字段结构）。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class DispatchData {

    private String schedulerRequestId;
    private String businessTaskId;
    private String rmfTaskId;
    /** 受理恒 queued。 */
    private String taskStatus;
    private String dispatchStatus;
    private boolean rmfResponseReceived;
    private boolean taskStateReceived;
    private boolean executionFinal;
    private String message;
    private long createdAt;
}
