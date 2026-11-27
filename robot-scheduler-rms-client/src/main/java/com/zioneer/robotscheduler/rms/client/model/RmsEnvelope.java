package com.zioneer.robotscheduler.rms.client.model;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * RMS 响应信封（实测契约）：{status, msg, data}，status 为 int（0=成功，非 0 为 RMS 错误码如 40410）。
 *
 * <p>成功判定不读 status——命令端点由 data.accepted/retriable/result_code 决定（201127 探针实测：
 * navigate/stop 的业务拒绝仍回 status=0 + accepted=false），status 仅保留契约可读性与 trace 对拍。
 * 裸根兼容：极老版本命令字段直接落在根级（无 data），由 {@code extras} 捕获后兜底转换。</p>
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class RmsEnvelope<T> {

    private Integer status;

    private String msg;

    private T data;

    /** 根级未知字段（裸根命令响应兜底用）。 */
    @JsonAnySetter
    private Map<String, Object> extras = new LinkedHashMap<>();
}
