package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

/** 强制释放（/scheduler/force-release-robot）响应 data：两分支键位不同，可空键按需出现。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ForceReleaseData {

    private String robotCode;
    private boolean released;
    /** 停止确认挂起是否被一并强制解除（解除后不再挡切图门禁）。 */
    private boolean stopHoldReleased;
    /** 幽灵交通占用/驻留是否被清空（仅离线机器人执行；在线机器人物理驻留不清理恒 false）。 */
    private boolean trafficReleased;
    /** 无占用分支（released=false）才有。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String message;
    /** 实际释放分支（released=true）才有。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String taskflowId;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String reason;
}
