package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 切换地图预检（/scheduler/pre-switch-check）响应 data。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class PreSwitchCheckData {

    private boolean allowed;
    private String checkResult;
    private List<String> reasons;
    private List<String> warnings;
    private String sceneCode;
    private String requestedSceneCode;
    private String fleetName;
    private RobotSummary robots;
    private TaskSummary tasks;
    private long checkedAt;

    /** 机器人忙闲统计。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class RobotSummary {
        private int total;
        private int busy;
        private int idle;
        private int stale;
        private List<BusyRobot> busyRobots;
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class BusyRobot {
        private String robotCode;
        private String fleetName;
        private String mode;
        private String currentPoint;
        private boolean stale;
        private long updatedAt;
    }

    /** 未终态任务统计。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class TaskSummary {
        private int pending;
        private int queued;
        private int running;
        private int other;
        private boolean truncated;
        private List<PendingTask> pendingTasks;
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class PendingTask {
        private String taskId;
        private String rmfTaskId;
        private String robotCode;
        private String category;
        private String taskStatus;
        private long updatedAt;
    }
}
