package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 机器人使用权查询（/scheduler/robot-use）响应 data。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class RobotUseData {

    private String robotCode;
    private String taskflowId;
    private Long ownedSinceMs;
    private Long ownerHeartbeatMs;
    private ExternalOperationData externalOperation;
    private boolean availableForNewTaskflow;
}
