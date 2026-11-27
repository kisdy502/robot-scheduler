package com.zioneer.robotscheduler.core.dispatch.response;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 运行时全量快照（/runtime/fleets/snapshot）响应 data。 */
@Getter
@Setter
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class RuntimeSnapshotData {

    private long generatedAt;
    private SceneResourceStatusData scene;
    private List<FleetAggregate> fleets;
    private List<RobotItem> robots;
    private List<TaskItem> tasks;
    private int taskTotal;
    private int taskListLimit;
    private Planning planning;
    private ChargerSummary chargers;
    private List<Component> components;

    /** 车队聚合行。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class FleetAggregate {
        private String fleetName;
        private String sceneCode;
        private String rmfLevel;
        private String bundleVersion;
        private int robotTotal;
        private int onlineCount;
        private int availableCount;
        private int idleCount;
        private int runningCount;
        private int chargingCount;
        private int errorCount;
        private int queuedTaskCount;
        private int runningTaskCount;
        private long lastHeartbeat;
        private String adapterStatus;
        private String rmfCoreStatus;
    }

    /** 机器人快照行。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class RobotItem {
        private String robotCode;
        private String robotName;
        private String fleetName;
        private String sceneCode;
        private String rmfLevel;
        private String slamMapCode;
        private String onlineStatus;
        private String mode;
        private boolean dispatchable;
        /** null=可派；不可派原因直出。 */
        private String dispatchBlockedReason;
        private String ownedByTaskflow;
        private Long ownedSinceMs;
        private boolean decommissioned;
        private Double battery;
        private String homePoint;
        private String currentPoint;
        private String targetPoint;
        private String currentMap;
        private Pose pose;
        private List<String> compatibleChargers;
        private String assignedChargerId;
        private String assignedChargerWaypoint;
        private String currentTaskId;
        private String schedulerRequestId;
        private String rmfTaskId;
        private String taskStatus;
        private long updatedAt;
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Pose {
        private double x;
        private double y;
        private double yaw;
        private String levelName;
        private int index;
    }

    /** 未终态任务行。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class TaskItem {
        private String taskId;
        private String schedulerRequestId;
        private String rmfTaskId;
        private String fleetName;
        private String robotCode;
        private String category;
        private String taskStatus;
        private String startPoint;
        private String targetPoint;
        private String endPoint;
        private String rmfLevel;
        private String errorMessage;
        private long createdAt;
        private long updatedAt;
    }

    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class ChargerSummary {
        private int total;
        private int available;
        private int occupied;
        private int error;
        private String lastError;
        private List<ChargerItem> items;
    }

    /** 充电桩行。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class ChargerItem {
        private String chargerId;
        private String chargerName;
        private String resourceType;
        private String connectorType;
        private String fleetName;
        private List<String> compatibleFleets;
        private String sceneCode;
        private String rmfLevel;
        private String mapCode;
        private String waypoint;
        private String rmfWaypoint;
        private String pointCode;
        private int status;
        private String occupiedBy;
        private String reservedBy;
        private long updatedAt;
    }

    /** 规划统计。 */
    @Getter
    @Setter
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Planning {
        private int robotCount;
        private long availableRobotCount;
        private int requestCount;
        private int queuedRequestCount;
        private int runningRequestCount;
    }

    /** 组件自检行（固定清单）。 */
    @Getter
    @Setter
    @AllArgsConstructor
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Component {
        private String component;
        private String status;
        private String message;
    }
}
