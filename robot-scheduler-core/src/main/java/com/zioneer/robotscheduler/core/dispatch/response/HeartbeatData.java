package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 使用权心跳（/scheduler/robot-use/heartbeat）响应 data。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class HeartbeatData {

    private String taskflowId;
    private long heartbeatMs;
}
