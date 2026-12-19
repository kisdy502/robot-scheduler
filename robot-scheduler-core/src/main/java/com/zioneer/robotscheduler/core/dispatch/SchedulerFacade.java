package com.zioneer.robotscheduler.core.dispatch;

import com.zioneer.robotscheduler.core.dispatch.request.AssignTaskCommand;
import com.zioneer.robotscheduler.core.dispatch.request.DispatchTaskCommand;
import com.zioneer.robotscheduler.core.dispatch.request.GotoPlaceCommand;
import com.zioneer.robotscheduler.core.dispatch.request.ListTasksQuery;
import com.zioneer.robotscheduler.core.dispatch.request.RuntimeSnapshotQuery;
import com.zioneer.robotscheduler.core.dispatch.request.StopTaskCommand;
import com.zioneer.robotscheduler.core.dispatch.response.AssignTaskData;
import com.zioneer.robotscheduler.core.dispatch.response.ChargerAssignData;
import com.zioneer.robotscheduler.core.dispatch.response.DispatchData;
import com.zioneer.robotscheduler.core.dispatch.response.ExternalOperationData;
import com.zioneer.robotscheduler.core.dispatch.response.ForceReleaseData;
import com.zioneer.robotscheduler.core.dispatch.response.HeartbeatData;
import com.zioneer.robotscheduler.core.dispatch.response.PreSwitchCheckData;
import com.zioneer.robotscheduler.core.dispatch.response.ResourcesStatusData;
import com.zioneer.robotscheduler.core.dispatch.response.RobotResourcesData;
import com.zioneer.robotscheduler.core.dispatch.response.RobotUseData;
import com.zioneer.robotscheduler.core.dispatch.response.SceneReloadData;
import com.zioneer.robotscheduler.core.dispatch.response.SceneResourceStatusData;
import com.zioneer.robotscheduler.core.dispatch.response.StopTaskData;
import com.zioneer.robotscheduler.core.dispatch.response.TaskListData;
import com.zioneer.robotscheduler.core.dispatch.response.TaskStatusData;
import com.zioneer.robotscheduler.core.dispatch.response.RuntimeSnapshotData;

import java.util.List;

/**
 * 调度门面：api 层对外端点对应的业务能力入口（接口与实现分离，便于 api 层 Mock 内核做契约测试）。
 *
 * <p>协议约定：入参多于 3 个的用业务 bean（request 包 Command/Query）；
 * 响应固定字段一律业务 bean（response 包 Data，wire 名 snake_case 由 Jackson 注解保证）。
 * 方法语义逐条对齐旧栈服务层（task_dispatch/task_cancel/task_query/resource/runtime_snapshot/pre_switch_check）。</p>
 */
public interface SchedulerFacade {

    /** POST /scheduler/assign-task：记录任务流占用的机器人（自动分配暂不支持，robot_code 必填）。 */
    AssignTaskData assignTask(AssignTaskCommand command);

    /** POST /scheduler/goto-place：点到点移动（统一移动入口）。 */
    DispatchData gotoPlace(GotoPlaceCommand command);

    /** POST /scheduler/dispatch_task：通用任务下发（已废弃保留兼容）。 */
    DispatchData dispatchTask(DispatchTaskCommand command);

    /** POST /scheduler/stop-task：取消任务。 */
    StopTaskData stopTask(StopTaskCommand command);

    /** GET /scheduler/rmf/tasks：任务列表。 */
    TaskListData listTasks(ListTasksQuery query);

    /** GET /scheduler/tasks/{task_id}/status：按业务任务 ID 查询。 */
    TaskStatusData queryTaskStatus(String taskId);

    /** GET /scheduler/tasks/status?scheduler_request_id=：按调度请求 ID 查询。 */
    TaskStatusData queryTaskStatusByRequestId(String schedulerRequestId);

    /** GET /scheduler/pre-switch-check：切换地图预检。 */
    PreSwitchCheckData preSwitchCheck(String sceneCode, String fleetName);

    /** POST /scheduler/release-robot：释放任务流占用的机器人（200 无 data）。 */
    void releaseRobot(String taskflowId, String robotCode);

    /** POST /scheduler/robot-use/heartbeat：使用权心跳（租约续期，长外部作业期间上层必调）。 */
    HeartbeatData ownershipHeartbeat(String taskflowId);

    /** POST /scheduler/force-release-robot：强制释放（运维逃生门，有活动任务 409）；
     *  使用权与停止确认挂起两套资源一并强制清空，清空后不再挡切图门禁。 */
    ForceReleaseData forceReleaseRobot(String robotCode, String reason);

    /** POST /scheduler/assign-charger：分配充电桩。 */
    ChargerAssignData assignCharger(String robotCode, List<String> chargerWaypointList, String resourceType);

    /** POST /scheduler/release-charger：释放充电桩（200 无 data）。 */
    void releaseCharger(String robotCode, String chargerWaypoint, String resourceType);

    /** GET /scheduler/robot-resources：机器人资源占用查询（旧栈语义恒空）。 */
    RobotResourcesData robotResources(String robotCode);

    /** POST /scheduler/release-resources：释放机器人全部资源（200 无 data）。 */
    void releaseResources(String robotCode);

    /** GET /scheduler/scene-resources/status：场景资源加载状态。 */
    SceneResourceStatusData sceneResourceStatus();

    /** POST /scheduler/scene-resources/reload（当前固定 skipped 响应，保持兼容）。 */
    SceneReloadData reloadSceneResources(List<String> resourceTypes, boolean applyRuntime);

    /** GET /resources/status（scene-resource/status + local_path）。 */
    ResourcesStatusData resourcesStatus();

    /** GET /runtime/fleets/snapshot：运行时全量快照。 */
    RuntimeSnapshotData runtimeSnapshot(RuntimeSnapshotQuery query);

    /** 外部业务作业通知；仅管理机器人使用状态，不执行质检或夹爪业务。 */
    ExternalOperationData startExternalOperation(String taskflowId, String robotCode, String operationId);

    ExternalOperationData finishExternalOperation(String taskflowId, String robotCode, String operationId);

    RobotUseData robotUse(String robotCode);
}
