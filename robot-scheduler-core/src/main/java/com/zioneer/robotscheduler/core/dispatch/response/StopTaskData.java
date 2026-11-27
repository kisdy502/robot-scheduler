package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** stop-task 响应 data。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class StopTaskData {

    private String taskId;
    private String robotCode;
    private String schedulerRequestId;
    private String rmfTaskId;
    private String stopRequestId;
    /** 取消受理恒 cancel_requested。 */
    private String taskStatus;
    private String dispatchStatus;
    private boolean rmfResponseReceived;
    private boolean taskStateReceived;
    private boolean executionFinal;
    private String message;
}
