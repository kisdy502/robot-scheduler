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
    /** 无占用分支（released=false）才有。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String message;
    /** 实际释放分支（released=true）才有。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String taskflowId;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String reason;
}
