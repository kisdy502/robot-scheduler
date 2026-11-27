package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.annotation.JsonAnyGetter;

import java.util.Map;

/** robot-resources 响应 data：旧栈语义资源记录恒空（序列化恒为 {}）。 */
public class RobotResourcesData {

    /** 空动态字段出口：无固定键，JSON 恒 {}。 */
    @JsonAnyGetter
    public Map<String, Object> getEmpty() {
        return Map.of();
    }
}
