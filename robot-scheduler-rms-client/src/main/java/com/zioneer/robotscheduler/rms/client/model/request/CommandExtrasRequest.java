package com.zioneer.robotscheduler.rms.client.model.request;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Map;

/**
 * pause-task / resume-task 命令请求体：params 展平到根级（对齐旧 Map 合并语义），cmd_id 附加。
 */
@Getter
@RequiredArgsConstructor
public class CommandExtrasRequest {

    @JsonProperty("cmd_id")
    private final String cmdId;

    private final Map<String, Object> params;

    @JsonAnyGetter
    public Map<String, Object> getParams() {
        return params == null ? Map.of() : params;
    }
}
