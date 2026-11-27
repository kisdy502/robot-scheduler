package com.zioneer.robotscheduler.rms.client.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/**
 * RMS 命令响应体（信封 data）：三态归一输入（accepted / retriable / message|reject_reason）。
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class RmsCommandBody {

    private Boolean accepted;

    /** null 时用调用方默认（navigate/stop=true，start-activity=false，旧栈语义）。 */
    private Boolean retriable;

    private String message;

    @JsonAlias("reject_reason")
    private String rejectReason;

    /** stop 幂等成功判据：NO_ACTIVE_TASK / BODY_STOP_TASK_REJECTED(already)。 */
    @JsonAlias("result_code")
    private String resultCode;

    private Map<String, Object> data;
}
