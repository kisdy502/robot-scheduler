package com.zioneer.robotscheduler.rms.client.model;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * RMS 响应信封（双契约兼容）：数值信封 {status:0, msg, data} 与布尔信封 {success, data}。
 *
 * <p>status 可能是数值（0=成功）或字符串（"success"），按 Object 容忍；
 * 裸根兼容：极老版本命令字段直接落在根级（无 data），由 {@code extras} 捕获后兜底转换。</p>
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class RmsEnvelope<T> {

    private Object status;

    private String msg;

    private Boolean success;

    private T data;

    /** 根级未知字段（裸根命令响应兜底用）。 */
    @JsonAnySetter
    private Map<String, Object> extras = new LinkedHashMap<>();
}
