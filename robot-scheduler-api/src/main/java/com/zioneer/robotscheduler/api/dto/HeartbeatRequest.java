package com.zioneer.robotscheduler.api.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;

/**
 * POST /api/v1/scheduler/robot-use/heartbeat 请求体。
 */
@Getter
@Setter
@Schema(name = "HeartbeatRequest", description = "使用权心跳（租约续期）")
public class HeartbeatRequest {

    @NotBlank
    @Schema(description = "Taskflow id", requiredMode = Schema.RequiredMode.REQUIRED)
    private String taskflowId;
}
