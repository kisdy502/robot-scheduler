package com.zioneer.robotscheduler.rms.client.model.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Map;

/**
 * start-activity 命令请求体（activity 为线上模板 code；label 可空省略）。
 */
@Getter
@RequiredArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StartActivityRequest {

    @JsonProperty("cmd_id")
    private final String cmdId;

    @JsonProperty("activity")
    private final String activity;

    @JsonProperty("label")
    private final String label;

    @JsonProperty("description")
    private final Map<String, Object> description;
}
