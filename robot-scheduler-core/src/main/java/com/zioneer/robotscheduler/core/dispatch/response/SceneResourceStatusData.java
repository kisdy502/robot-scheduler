package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 场景资源加载状态（/scheduler/scene-resources/status）响应 data。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class SceneResourceStatusData {

    private boolean configured;
    private String sceneCode;
    private String bundleVersion;
    private String status;
    private String source;
    private Long loadedAt;
    private List<String> resourceTypes;
    private List<String> rmfLevels;
    private String lastError;
}
