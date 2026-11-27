package com.zioneer.robotscheduler.rms.client.model.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * stop 命令请求体（body_task_id 可空省略：无业务任务 ID 时停止当前任务）。
 */
@Getter
@RequiredArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StopRequest {

    @JsonProperty("running_cmd_id")
    private final String runningCmdId;

    @JsonProperty("stop_cmd_id")
    private final String stopCmdId;

    @JsonProperty("body_task_id")
    private final String bodyTaskId;
}
