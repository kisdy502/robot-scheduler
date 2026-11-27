package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 场景资源重载（/scheduler/scene-resources/reload）响应 data：旧栈固定 skipped。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class SceneReloadData {

    private String status;
    private String action;
    private boolean resourceUpdateEnabled;
    private String message;
    private String sceneCode;
    private String requestedBundleVersion;
    private List<String> resourceTypes;
    private List<String> changedTypes;
    private List<String> restartRequired;
    private List<String> restartTargets;
    private boolean restartExecuted;
    private List<RuntimeReload> runtimeReload;

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class RuntimeReload {
        private String component;
        private boolean success;
        private String action;
        private String message;
    }
}
