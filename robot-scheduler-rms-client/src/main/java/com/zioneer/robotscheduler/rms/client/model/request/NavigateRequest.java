package com.zioneer.robotscheduler.rms.client.model.request;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Map;

/**
 * navigate 命令请求体（真机契约：cmd_id 字符串、destination 嵌套、speed_limit 可空省略）。
 */
@Getter
@RequiredArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class NavigateRequest {

    @JsonProperty("cmd_id")
    private final String cmdId;

    @JsonProperty("map_name")
    private final String mapName;

    @JsonProperty("destination")
    private final Destination destination;

    @JsonProperty("speed_limit")
    private final Double speedLimit;

    @JsonProperty("description")
    private final Map<String, Object> description;

    @Getter
    @RequiredArgsConstructor
    public static class Destination {

        private final double x;

        private final double y;

        private final double yaw;
    }
}
