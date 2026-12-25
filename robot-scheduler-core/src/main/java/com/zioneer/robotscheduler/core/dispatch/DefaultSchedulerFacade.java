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
import com.zioneer.robotscheduler.core.dispatch.response.TaskStateData;
import com.zioneer.robotscheduler.core.dispatch.response.TaskStatusData;
import com.zioneer.robotscheduler.core.dispatch.response.RuntimeSnapshotData;
import com.zioneer.robotscheduler.core.fleet.RobotAvailabilityService;
import com.zioneer.robotscheduler.common.scheduler.SchedulerConstants;
import com.zioneer.robotscheduler.common.scheduler.task.DispatchStatus;
import com.zioneer.robotscheduler.common.scheduler.task.TaskCategories;
import com.zioneer.robotscheduler.common.scheduler.task.TaskStatus;
import com.zioneer.robotscheduler.core.charger.ChargerInfo;
import com.zioneer.robotscheduler.core.charger.ChargerPoolPort;
import com.zioneer.robotscheduler.core.event.SchedulerEventBus;
import com.zioneer.robotscheduler.core.fleet.FleetStateMirror;
import com.zioneer.robotscheduler.core.fleet.RobotSnapshot;
import com.zioneer.robotscheduler.core.fleet.TaskAssignmentRegistry;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.repository.TaskRecord;
import com.zioneer.robotscheduler.core.repository.TaskRecordRepository;
import com.zioneer.robotscheduler.core.task.TaskGoal;
import com.zioneer.robotscheduler.core.task.TaskStateEvent;
import com.zioneer.robotscheduler.core.task.TaskStateMirror;
import com.zioneer.robotscheduler.core.task.TaskExecutionEngine;
import com.zioneer.robotscheduler.core.traffic.TrafficRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 门面默认实现（P1：受理/记录/查询/资源闭环 + 镜像聚合；内核执行链路 P3 接入）。
 *
 * <p>查询判定链对齐旧栈 resolve_polished_task_status：
 * task_state（终态优先）&gt; cancel_requested &gt; 回执 errors &gt; 回执超时 &gt; published=queued &gt; unknown。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DefaultSchedulerFacade implements SchedulerFacade {

    private static final Set<String> VALID_END_ACTIONS = Set.of("standby", "return_home", "return_idle_zone");

    private final TaskRecordRepository taskRecordRepository;
    private final ChargerPoolPort chargerPool;
    private final TaskStateMirror taskStateMirror;
    private final FleetStateMirror fleetStateMirror;
    private final TaskAssignmentRegistry assignmentRegistry;
    private final SchedulerEventBus eventBus;
    private final MapManager mapManager;
    private final TaskExecutionEngine executionEngine;
    private final RobotAvailabilityService availability;
    private final TrafficRegistry trafficRegistry;

    @Override
    public ExternalOperationData startExternalOperation(String owner, String robot, String operation) {
        try (var binding = mapManager.bindTask()) {
            availability.assertExternalStartAllowed(robot);
            return operationData(assignmentRegistry.startOperation(owner, robot, operation));
        }
    }

    @Override
    public ExternalOperationData finishExternalOperation(String owner, String robot, String operation) {
        return operationData(assignmentRegistry.finishOperation(owner, robot, operation));
    }

    @Override
    public RobotUseData robotUse(String robot) {
        if (robot == null || robot.isBlank()) throw SchedulerHttpException.badRequest("robot_code is required");
        synchronized (assignmentRegistry) {
            String owner = assignmentRegistry.ownerOf(robot);
            if (owner != null) {
                assignmentRegistry.touch(owner);
            }
            var operation = assignmentRegistry.activeOperation(robot);
            RobotUseData data = new RobotUseData();
            data.setRobotCode(robot);
            data.setTaskflowId(owner);
            data.setOwnedSinceMs(owner == null ? null : assignmentRegistry.ownerSince(owner));
            data.setOwnerHeartbeatMs(owner == null ? null : assignmentRegistry.ownerHeartbeat(owner));
            data.setExternalOperation(operation == null ? null : operationData(operation));
            data.setAvailableForNewTaskflow(assignmentRegistry.canAllocate(robot, null));
            return data;
        }
    }

    /** 使用权心跳（租约续期）：上层业务流存续期间的显式活动信号（长外部作业期间必调）。 */
    @Override
    public HeartbeatData ownershipHeartbeat(String taskflowId) {
        if (taskflowId == null || taskflowId.isBlank()) {
            throw SchedulerHttpException.badRequest("taskflow_id is required");
        }
        synchronized (assignmentRegistry) {
            Long heartbeat = assignmentRegistry.ownerHeartbeat(taskflowId);
            if (heartbeat == null) {
                throw SchedulerHttpException.notFound("taskflow holds no robot: " + taskflowId);
            }
            assignmentRegistry.touch(taskflowId);
            HeartbeatData data = new HeartbeatData();
            data.setTaskflowId(taskflowId);
            data.setHeartbeatMs(System.currentTimeMillis());
            return data;
        }
    }

    /**
     * 强制释放（运维逃生门，资源清空通路统一）：有活动调度任务时 409（先 stop 再来）；
     * 否则三层资源一并强制清空——①使用权 ②停止确认挂起 ③交通占用/驻留（仅离线机器人，
     * 断电重启恢复出的幽灵占用驻留永远等不到状态帧更新，物理驻留语义已失效；在线机器人
     * 的驻留是真实物理资源，误清会让在途任务失去占用约束）。清空后不再挡切图门禁。
     */
    @Override
    public ForceReleaseData forceReleaseRobot(String robotCode, String reason) {
        if (robotCode == null || robotCode.isBlank()) throw SchedulerHttpException.badRequest("robot_code is required");
        String owner;
        boolean usageReleased;
        synchronized (assignmentRegistry) {
            owner = assignmentRegistry.ownerOf(robotCode);
            if (owner != null && !assignmentRegistry.forceRelease(robotCode, reason)) {
                throw SchedulerHttpException.conflict(
                        "机器人存在未终态调度任务，请先 stop-task 后再强制释放: owner=" + owner);
            }
            usageReleased = owner != null;
        }
        // 停止确认挂起/交通占用是另一套资源（TrafficRegistry 自带锁，不嵌使用权锁避免锁序风险）
        boolean stopHoldReleased = trafficRegistry.forceReleaseStopHold(robotCode, reason);
        boolean trafficReleased = isOffline(robotCode)
                ? trafficRegistry.forceReleaseTraffic(robotCode, reason) : false;
        ForceReleaseData data = new ForceReleaseData();
        data.setRobotCode(robotCode);
        data.setReleased(usageReleased);
        data.setStopHoldReleased(stopHoldReleased);
        data.setTrafficReleased(trafficReleased);
        if (usageReleased) {
            data.setTaskflowId(owner);
            data.setReason(reason);
        }
        if (!usageReleased && !stopHoldReleased && !trafficReleased) {
            data.setMessage("机器人无使用权占用、无停止确认挂起、无幽灵交通占用（无需释放）");
        }
        return data;
    }

    /** 离线判定：镜像无帧（幽灵/从未上线）或帧超过 15s TTL（对齐 LIVE_ROBOT_ONLINE_TTL_MILLIS）。 */
    private boolean isOffline(String robotCode) {
        return fleetStateMirror.find(robotCode)
                .map(snapshot -> !fleetStateMirror.isOnline(snapshot))
                .orElse(true);
    }

    private ExternalOperationData operationData(TaskAssignmentRegistry.OperationUse operation) {
        ExternalOperationData data = new ExternalOperationData();
        data.setRobotCode(operation.robotCode());
        data.setTaskflowId(operation.taskflowId());
        data.setOperationId(operation.operationId());
        data.setState(operation.state());
        data.setStartedAt(operation.startedAt());
        data.setFinishedAt(operation.finishedAt());
        return data;
    }

    /**
     * 内核任务状态回执入口：首次收到某调度请求的事件时回填记录的 rmf_task_id 与受理状态
     * （对齐旧栈 _on_api_response 的记录更新语义）。
     */
    @EventListener
    public void onTaskStateEvent(TaskStateEvent event) {
        String requestId = event.schedulerRequestId();
        if (requestId == null || requestId.isBlank()) {
            return;
        }
        taskRecordRepository.findBySchedulerRequestId(requestId).ifPresent(record -> {
            boolean changed = record.getRmfTaskId() == null;
            record.setRmfTaskId(event.taskId());
            if (record.getDispatchStatus() == DispatchStatus.PUBLISHED) {
                record.setDispatchStatus(DispatchStatus.RMF_RESPONSE_RECEIVED);
            }
            record.setUpdatedAtMillis(System.currentTimeMillis());
            if (changed) {
                taskRecordRepository.update(record);
            }
        });
    }

    @Override
    public AssignTaskData assignTask(AssignTaskCommand command) {
        // 旧栈语义：自动分配需要车队状态集成，当前 robot_code 必填，否则 501
        if (command.robotCode() == null || command.robotCode().isBlank()) {
            throw new SchedulerHttpException(501,
                    "automatic robot allocation requires fleet state integration; robot_code is required for now");
        }
        assignmentRegistry.assign(command.taskflowId(), command.robotCode());
        AssignTaskData data = new AssignTaskData();
        data.setRobotCode(command.robotCode());
        return data;
    }

    @Override
    public void releaseRobot(String taskflowId, String robotCode) {
        if (taskflowId == null || taskflowId.isBlank()) {
            throw SchedulerHttpException.badRequest("taskflow_id is required");
        }
        assignmentRegistry.release(taskflowId, robotCode);
    }

    @Override
    public DispatchData gotoPlace(GotoPlaceCommand command) {
        try (var admissionBinding = mapManager.bindTask()) {
            if (command.navTargetPoint() == null || command.navTargetPoint().isBlank()) {
                throw SchedulerHttpException.badRequest("nav_target_point is required");
            }
            requireMapForDispatch();
            validateEarliestStartTime(command.earliestStartTime());
            return createDispatchRecord(new DispatchAdmission(TaskCategories.GO_TO_PLACE, command.taskflowId(),
                    command.taskId(), command.taskTemplateCode(), command.robotCode(), null,
                    command.navTargetPoint(), command.parameters(), command.robotGroup(), null));
        }
    }

    /**
     * 无图受理防线：地图未加载时导航任务一律 503 fail-fast（受理即拒），
     * 明确提示上传入口——避免"受理成功后异步失败：目标点位不存在"的误导性错误。
     */
    private void requireMapForDispatch() {
        if (!mapManager.isLoaded()) {
            throw SchedulerHttpException.serviceUnavailable(
                    "当前未加载地图，导航任务无法受理；请先通过 /api/v1/maps/upload 上传并激活地图");
        }
    }

    @Override
    public DispatchData dispatchTask(DispatchTaskCommand command) {
        try (var admissionBinding = mapManager.bindTask()) {
            String taskTemplateType = command.taskTemplateType();
            if (taskTemplateType == null || taskTemplateType.isBlank()) {
                throw SchedulerHttpException.badRequest("task_template_type is required");
            }
            if (TaskCategories.REMOVED_TYPES.contains(taskTemplateType)) {
                throw SchedulerHttpException.badRequest(
                        "task_template_type '" + taskTemplateType + "' is no longer supported; use 'swap_battery'");
            }
            requireMapForDispatch();
            validateEndAction(command.endAction());
            validateEarliestStartTime(command.earliestStartTime());
            validateFleetGroupConsistency(command.fleetName(), command.robotGroup());
            String category = TaskCategories.normalize(taskTemplateType);
            if (TaskCategories.RETURN_HOME.equals(category)) {
                validateReturnHome(command.robotCode(), command.navEndPoint(), command.parameters());
            }
            // 目标点类型约束（受理即拒，不入队）：质检→作业点，充电→充电位
            validateTargetPointType(category, command.navStartPoint(), command.navEndPoint(), command.parameters());
            return createDispatchRecord(new DispatchAdmission(category, command.taskflowId(), command.taskId(),
                    command.taskTemplateCode(), command.robotCode(), command.navStartPoint(), command.navEndPoint(),
                    command.parameters(), command.robotGroup(), command.fleetName()));
        }
    }

    @Override
    public StopTaskData stopTask(StopTaskCommand command) {
        Optional<TaskRecord> record = locateRecord(command.taskId(), command.rmfTaskId(), command.robotCode());
        if (record.isEmpty()) {
            throw SchedulerHttpException.notFound("task status record not found");
        }
        TaskRecord taskRecord = record.get();
        // 取消也是业务流活动 → 所有权心跳续期
        if (taskRecord.getPayload() != null && taskRecord.getPayload().get("taskflow_id") != null) {
            assignmentRegistry.touch(String.valueOf(taskRecord.getPayload().get("taskflow_id")));
        }
        if (taskRecord.getRmfTaskId() == null) {
            throw SchedulerHttpException.conflict(
                    "task has not received an RMF task id yet and cannot be canceled");
        }
        // 幂等 + 并发防双写：条件更新（仅当 cancel_request 为空时写入）恰好一个并发 stop 胜出；
        // 落败方重读记录按当前状态返回（已 cancel_requested 的任务保持可寻址）
        Map<String, Object> cancelRequest = taskRecord.getCancelRequest();
        if (cancelRequest == null) {
            cancelRequest = new LinkedHashMap<>();
            cancelRequest.put("stop_request_id", UUID.randomUUID().toString());
            cancelRequest.put("reason", command.reason());
            cancelRequest.put("requested_at", System.currentTimeMillis());
            if (!taskRecordRepository.requestCancel(taskRecord.getId(), cancelRequest,
                    DispatchStatus.CANCEL_REQUESTED)) {
                TaskRecord fresh = taskRecordRepository.findByRmfTaskId(taskRecord.getRmfTaskId())
                        .orElse(taskRecord);
                return buildStopResponse(fresh);
            }
            // 响应用局部对象同步展示（落库以条件更新为准，不再整实体回写——
            // 整实体回写会拿受理时读出的旧快照覆盖并发写入的其他列）
            taskRecord.setCancelRequest(cancelRequest);
            taskRecord.setDispatchStatus(DispatchStatus.CANCEL_REQUESTED);
            taskRecord.setUpdatedAtMillis(System.currentTimeMillis());
            // 内核取消链路：排队→canceled；执行中→机器人 stop + completed+cancellation（fork 语义）；
            // 内核态丢失（重启孤儿）→ 止损取消。robot_code 回退：自动分配任务受理时未指定，
            // 记录字段可能为空，取请求参数兜底（孤儿取消发 stop 依赖它）
            String effectiveRobot = taskRecord.getRobotCode() != null && !taskRecord.getRobotCode().isBlank()
                    ? taskRecord.getRobotCode() : command.robotCode();
            executionEngine.cancel(taskRecord.getRmfTaskId(), taskRecord, effectiveRobot, command.reason());
        }
        return buildStopResponse(taskRecord);
    }

    @Override
    public TaskListData listTasks(ListTasksQuery query) {
        if (query.limit() <= 0) {
            throw SchedulerHttpException.badRequest("limit must be a positive integer");
        }
        int effectiveLimit = Math.min(query.limit(), SchedulerConstants.MAX_RMF_TASK_LIST_LIMIT);
        List<TaskListData.TaskListItem> tasks = new ArrayList<>();
        for (TaskStateEvent event : taskStateMirror.list()) {
            TaskStatus resolved = resolveMirrorStatus(event);
            if (!query.executionFinal() && resolved.isTerminal()) {
                continue;
            }
            if (query.status() != null && !query.status().isBlank() && !query.status().equals(resolved.wireName())) {
                continue;
            }
            if (query.robotCode() != null && !query.robotCode().isBlank()
                    && !query.robotCode().equals(event.assignedRobotName())) {
                continue;
            }
            TaskListData.TaskListItem row = new TaskListData.TaskListItem();
            row.setRmfTaskId(event.taskId());
            TaskRecord record = taskRecordRepository.findByRmfTaskId(event.taskId()).orElse(null);
            row.setBusinessTaskId(record == null ? event.taskId() : record.getBusinessTaskId());
            row.setRobotCode(event.assignedRobotName());
            row.setCategory(event.category());
            row.setTaskStatus(resolved.wireName());
            row.setExecutionFinal(resolved.isTerminal());
            row.setMessage(resolveTaskMessage(event, resolved));
            row.setUpdatedAt(event.emittedAtMillis());
            if (query.verbose()) {
                TaskListData.Raw raw = new TaskListData.Raw();
                raw.setTaskState(toTaskStateJson(event));
                row.setRaw(raw);
            }
            tasks.add(row);
        }
        TaskListData data = new TaskListData();
        data.setTasks(tasks.size() > effectiveLimit ? tasks.subList(0, effectiveLimit) : tasks);
        data.setCount(Math.min(tasks.size(), effectiveLimit));
        data.setTotal(tasks.size());
        data.setExecutionFinalIncluded(query.executionFinal());
        return data;
    }

    @Override
    public TaskStatusData queryTaskStatus(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw SchedulerHttpException.badRequest("task_id is required");
        }
        return taskRecordRepository.findByBusinessTaskId(taskId)
                .map(this::buildStatusResponse)
                .orElseThrow(() -> SchedulerHttpException.notFound("task status record not found: " + taskId));
    }

    @Override
    public TaskStatusData queryTaskStatusByRequestId(String schedulerRequestId) {
        if (schedulerRequestId == null || schedulerRequestId.isBlank()) {
            throw SchedulerHttpException.badRequest("scheduler_request_id is required");
        }
        return taskRecordRepository.findBySchedulerRequestId(schedulerRequestId)
                .map(this::buildStatusResponse)
                .orElseThrow(() -> SchedulerHttpException.notFound(
                        "task status record not found: " + schedulerRequestId));
    }

    @Override
    public PreSwitchCheckData preSwitchCheck(String sceneCode, String fleetName) {
        List<RobotSnapshot> robots = fleetStateMirror.listByFleet(fleetName);
        PreSwitchCheckData data = new PreSwitchCheckData();
        data.setSceneCode(sceneCode);
        data.setRequestedSceneCode(sceneCode);
        data.setFleetName(fleetName);
        data.setCheckedAt(System.currentTimeMillis());
        data.setWarnings(List.of());
        if (robots.isEmpty()) {
            // 旧栈语义：看不到 fleet_states 时 unknown 且 allowed=true
            data.setAllowed(true);
            data.setCheckResult("unknown");
            data.setReasons(List.of());
            data.setRobots(emptyRobotSummary());
            data.setTasks(emptyTaskSummary());
            return data;
        }
        List<PreSwitchCheckData.BusyRobot> busyRobots = new ArrayList<>();
        int busy = 0;
        int idle = 0;
        int stale = 0;
        for (RobotSnapshot robot : robots) {
            boolean staleRobot = !fleetStateMirror.isOnline(robot);
            if (staleRobot) {
                stale++;
            }
            if ("running".equals(robot.getMode())) {
                busy++;
                if (busyRobots.size() < SchedulerConstants.PRE_SWITCH_CHECK_MAX_DETAIL_ITEMS) {
                    PreSwitchCheckData.BusyRobot row = new PreSwitchCheckData.BusyRobot();
                    row.setRobotCode(robot.getRobotCode());
                    row.setFleetName(robot.getFleetName());
                    row.setMode(robot.getMode());
                    row.setCurrentPoint(robot.getTargetPoint());
                    row.setStale(staleRobot);
                    row.setUpdatedAt(robot.getUpdatedAtMillis());
                    busyRobots.add(row);
                }
            } else if ("idle".equals(robot.getMode()) || "waiting".equals(robot.getMode())
                    || "charging".equals(robot.getMode())) {
                idle++;
            }
        }
        List<PreSwitchCheckData.PendingTask> pendingTasks = new ArrayList<>();
        int queued = 0;
        int running = 0;
        int other = 0;
        boolean truncated = false;
        for (TaskStateEvent event : taskStateMirror.list()) {
            TaskStatus status = resolveMirrorStatus(event);
            if (status.isTerminal()) {
                continue;
            }
            if (TaskStatus.QUEUED.equals(status)) {
                queued++;
            } else if (TaskStatus.RUNNING.equals(status)) {
                running++;
            } else {
                other++;
            }
            if (pendingTasks.size() >= SchedulerConstants.PRE_SWITCH_CHECK_MAX_DETAIL_ITEMS) {
                truncated = true;
            } else {
                PreSwitchCheckData.PendingTask row = new PreSwitchCheckData.PendingTask();
                row.setTaskId(event.taskId());
                row.setRmfTaskId(event.taskId());
                row.setRobotCode(event.assignedRobotName());
                row.setCategory(event.category());
                row.setTaskStatus(status.wireName());
                row.setUpdatedAt(event.emittedAtMillis());
                pendingTasks.add(row);
            }
        }
        int pendingTotal = queued + running + other;
        List<String> reasons = new ArrayList<>();
        if (busy > 0) {
            reasons.add("robots are running");
        }
        if (pendingTotal > 0) {
            reasons.add("tasks are pending");
        }
        String checkResult = busy > 0 && pendingTotal > 0 ? "robots_and_tasks_busy"
                : busy > 0 ? "robots_running"
                : pendingTotal > 0 ? "tasks_pending"
                : "ready";
        data.setAllowed(reasons.isEmpty());
        data.setCheckResult(checkResult);
        data.setReasons(reasons);
        PreSwitchCheckData.RobotSummary robotSummary = new PreSwitchCheckData.RobotSummary();
        robotSummary.setTotal(robots.size());
        robotSummary.setBusy(busy);
        robotSummary.setIdle(idle);
        robotSummary.setStale(stale);
        robotSummary.setBusyRobots(busyRobots);
        data.setRobots(robotSummary);
        PreSwitchCheckData.TaskSummary taskSummary = new PreSwitchCheckData.TaskSummary();
        taskSummary.setPending(queued);
        taskSummary.setQueued(queued);
        taskSummary.setRunning(running);
        taskSummary.setOther(other);
        taskSummary.setTruncated(truncated);
        taskSummary.setPendingTasks(pendingTasks);
        data.setTasks(taskSummary);
        return data;
    }

    @Override
    public ChargerAssignData assignCharger(String robotCode, List<String> chargerWaypointList, String resourceType) {
        if (robotCode == null || robotCode.isBlank()) {
            throw SchedulerHttpException.badRequest("robot_code is required");
        }
        Optional<ChargerInfo> allocated = chargerPool.allocate(robotCode, null, chargerWaypointList, resourceType);
        if (allocated.isEmpty()) {
            String detail = chargerWaypointList == null || chargerWaypointList.isEmpty()
                    ? "no charger is available"
                    : "no candidate charger is available";
            throw SchedulerHttpException.conflict(detail);
        }
        ChargerAssignData data = new ChargerAssignData();
        data.setChargerWaypoint(allocated.get().getRmfWaypoint());
        return data;
    }

    @Override
    public void releaseCharger(String robotCode, String chargerWaypoint, String resourceType) {
        boolean hasTarget = (robotCode != null && !robotCode.isBlank())
                || (chargerWaypoint != null && !chargerWaypoint.isBlank());
        if (!hasTarget) {
            throw SchedulerHttpException.badRequest("robot_code or charger_waypoint is required");
        }
        chargerPool.release(robotCode, chargerWaypoint, resourceType);
    }

    @Override
    public RobotResourcesData robotResources(String robotCode) {
        // 旧栈语义：资源记录恒空，保持 {}
        return new RobotResourcesData();
    }

    @Override
    public void releaseResources(String robotCode) {
        if (robotCode == null || robotCode.isBlank()) {
            throw SchedulerHttpException.badRequest("robot_code is required");
        }
        chargerPool.release(robotCode, null, null);
    }

    @Override
    public SceneResourceStatusData sceneResourceStatus() {
        // 数据源为单 json 地图元数据（MapManager）；对外字段结构保持旧契约
        SceneResourceStatusData data = new SceneResourceStatusData();
        fillSceneStatus(data);
        return data;
    }

    private void fillSceneStatus(SceneResourceStatusData data) {
        if (mapManager.isLoaded()) {
            var metadata = mapManager.activeMetadata().orElseThrow();
            data.setConfigured(true);
            data.setSceneCode(metadata.getMapName());
            data.setBundleVersion(metadata.getVersionInfo().getVersion());
            data.setStatus("active");
            data.setSource("map_json");
            data.setLoadedAt(mapManager.loadedAt() == null ? null
                    : mapManager.loadedAt().toEpochMilli());
            data.setResourceTypes(List.of("map_metadata"));
            data.setRmfLevels(mapManager.activeGraph()
                    .map(graph -> graph.floorIds()).orElse(List.of()));
        } else {
            data.setConfigured(false);
            data.setStatus("not_loaded");
            data.setResourceTypes(List.of());
            data.setRmfLevels(List.of());
        }
        data.setLastError(null);
    }

    @Override
    public SceneReloadData reloadSceneResources(List<String> resourceTypes, boolean applyRuntime) {
        // 旧栈固定 skipped 响应（scene resource reload 已临时禁用），保持字段一模一样
        SceneReloadData.RuntimeReload runtimeReload = new SceneReloadData.RuntimeReload();
        runtimeReload.setComponent("runtime_consumers");
        runtimeReload.setSuccess(true);
        runtimeReload.setAction("skipped");
        runtimeReload.setMessage("resource update disabled");
        SceneReloadData data = new SceneReloadData();
        data.setStatus("skipped");
        data.setAction("reload");
        data.setResourceUpdateEnabled(false);
        data.setMessage(
                "scene resource reload/sync is temporarily disabled; using existing local current scene resources");
        data.setResourceTypes(resourceTypes == null ? List.of() : resourceTypes);
        data.setChangedTypes(List.of());
        data.setRestartRequired(List.of());
        data.setRestartTargets(List.of());
        data.setRestartExecuted(false);
        data.setRuntimeReload(List.of(runtimeReload));
        return data;
    }

    @Override
    public ResourcesStatusData resourcesStatus() {
        ResourcesStatusData data = new ResourcesStatusData();
        fillSceneStatus(data);
        data.setLocalPath(null);
        return data;
    }

    @Override
    public RuntimeSnapshotData runtimeSnapshot(RuntimeSnapshotQuery query) {
        String sceneCode = query.sceneCode();
        String fleetName = query.fleetName();
        String rmfLevel = query.rmfLevel();
        int effectiveLimit = Math.max(1, Math.min(query.taskLimit(), SchedulerConstants.MAX_RUNTIME_TASK_LIST_LIMIT));
        RuntimeSnapshotData data = new RuntimeSnapshotData();
        data.setGeneratedAt(System.currentTimeMillis());
        data.setScene(sceneResourceStatus());

        List<RobotSnapshot> robots = fleetStateMirror.listByFleet(fleetName).stream()
                .filter(robot -> rmfLevel == null || rmfLevel.isBlank() || rmfLevel.equals(robot.getMap()))
                .toList();

        Map<String, List<TaskStateEvent>> activeTasksByRobot = new HashMap<>();
        List<TaskStateEvent> activeTasks = new ArrayList<>();
        for (TaskStateEvent event : taskStateMirror.list()) {
            TaskStatus status = resolveMirrorStatus(event);
            if (status.isTerminal()) {
                continue;
            }
            activeTasks.add(event);
            if (event.assignedRobotName() != null) {
                activeTasksByRobot.computeIfAbsent(event.assignedRobotName(), k -> new ArrayList<>()).add(event);
            }
        }

        List<RuntimeSnapshotData.RobotItem> robotRows = new ArrayList<>();
        Map<String, RuntimeSnapshotData.FleetAggregate> fleetAggregates = new LinkedHashMap<>();
        for (RobotSnapshot robot : robots) {
            boolean online = fleetStateMirror.isOnline(robot);
            // 引擎视角的可派发判定（含地图一致性/离图/移动检测）且必须在线
            boolean dispatchable = online && robot.isDispatchable();
            TaskStateEvent currentTask = activeTasksByRobot.getOrDefault(robot.getRobotCode(), List.of())
                    .stream().findFirst().orElse(null);
            RuntimeSnapshotData.RobotItem row = new RuntimeSnapshotData.RobotItem();
            row.setRobotCode(robot.getRobotCode());
            row.setRobotName(robot.getRobotName());
            row.setFleetName(robot.getFleetName());
            row.setSceneCode(sceneCode);
            row.setRmfLevel(robot.getMap());
            row.setSlamMapCode(robot.getSlamMapCode());
            row.setOnlineStatus(online ? "online" : "offline");
            row.setMode(robot.getMode());
            row.setDispatchable(dispatchable);
            // 不可派原因直出（null=可派）：使用权占用/停止确认/地图不一致/离图——排障不再靠猜
            row.setDispatchBlockedReason(dispatchable ? null
                    : online ? robot.getDispatchBlockedReason() : "机器人离线");
            row.setOwnedByTaskflow(robot.getOwnedByTaskflow());
            row.setOwnedSinceMs(robot.getOwnedSinceMillis());
            row.setDecommissioned(Boolean.TRUE.equals(robot.getDecommissioned()));
            row.setBattery(robot.getBattery() == null ? null
                    : Math.round(robot.getBattery() * 10.0) / 10.0);
            row.setHomePoint(robot.getHomeWaypoint());
            row.setCurrentPoint(robot.getMap());
            row.setTargetPoint(robot.getTargetPoint());
            row.setCurrentMap(robot.getMap());
            if (robot.getX() == 0 && robot.getY() == 0 && robot.getYaw() == 0 && robot.getMap() == null) {
                row.setPose(null);
            } else {
                RuntimeSnapshotData.Pose pose = new RuntimeSnapshotData.Pose();
                pose.setX(robot.getX());
                pose.setY(robot.getY());
                pose.setYaw(robot.getYaw());
                pose.setLevelName(robot.getMap() == null ? "" : robot.getMap());
                pose.setIndex(0);
                row.setPose(pose);
            }
            row.setCompatibleChargers(robot.getCompatibleChargers());
            row.setCurrentTaskId(currentTask == null ? null : currentTask.taskId());
            row.setRmfTaskId(currentTask == null ? null : currentTask.taskId());
            row.setTaskStatus(currentTask == null ? null
                    : resolveMirrorStatus(currentTask).wireName());
            row.setUpdatedAt(robot.getUpdatedAtMillis());
            robotRows.add(row);

            RuntimeSnapshotData.FleetAggregate fleet = fleetAggregates.computeIfAbsent(
                    robot.getFleetName() == null ? SchedulerConstants.DEFAULT_FLEET_NAME : robot.getFleetName(),
                    k -> newFleetAggregate(k, sceneCode));
            fleet.setRobotTotal(fleet.getRobotTotal() + 1);
            if (online) {
                fleet.setOnlineCount(fleet.getOnlineCount() + 1);
            }
            if (dispatchable) {
                fleet.setAvailableCount(fleet.getAvailableCount() + 1);
            }
            incrementModeCount(fleet, robot.getMode());
            fleet.setLastHeartbeat(Math.max(fleet.getLastHeartbeat(), robot.getUpdatedAtMillis()));
        }
        for (TaskStateEvent event : activeTasks) {
            String fleetKey = event.assignedFleet() == null ? SchedulerConstants.DEFAULT_FLEET_NAME
                    : event.assignedFleet();
            RuntimeSnapshotData.FleetAggregate fleet = fleetAggregates.get(fleetKey);
            if (fleet != null) {
                fleet.setQueuedTaskCount(fleet.getQueuedTaskCount() + 1);
                if (TaskStatus.RUNNING.equals(resolveMirrorStatus(event))) {
                    fleet.setRunningTaskCount(fleet.getRunningTaskCount() + 1);
                }
            }
        }

        List<RuntimeSnapshotData.TaskItem> taskRows = new ArrayList<>();
        for (TaskStateEvent event : activeTasks) {
            RuntimeSnapshotData.TaskItem row = new RuntimeSnapshotData.TaskItem();
            row.setTaskId(event.taskId());
            row.setSchedulerRequestId(event.schedulerRequestId());
            row.setRmfTaskId(event.taskId());
            row.setFleetName(event.assignedFleet());
            row.setRobotCode(event.assignedRobotName());
            row.setCategory(event.category());
            row.setTaskStatus(resolveMirrorStatus(event).wireName());
            row.setCreatedAt(event.emittedAtMillis());
            row.setUpdatedAt(event.emittedAtMillis());
            taskRows.add(row);
        }

        List<ChargerInfo> chargers = chargerPool.list(fleetName);
        int chargerAvailable = 0;
        int chargerOccupied = 0;
        int chargerError = 0;
        List<RuntimeSnapshotData.ChargerItem> chargerItems = new ArrayList<>();
        for (ChargerInfo charger : chargers) {
            if (charger.getStatus() == 0) {
                chargerAvailable++;
            } else if (charger.getStatus() == 1) {
                chargerOccupied++;
            } else {
                chargerError++;
            }
            RuntimeSnapshotData.ChargerItem item = new RuntimeSnapshotData.ChargerItem();
            item.setChargerId(charger.getChargerId());
            item.setChargerName(charger.getName());
            item.setResourceType(charger.getResourceType());
            item.setConnectorType(charger.getConnectorType());
            item.setFleetName(charger.getFleetName());
            item.setCompatibleFleets(charger.getCompatibleFleets());
            item.setSceneCode(charger.getSceneCode());
            item.setRmfLevel(charger.getRmfLevel());
            item.setMapCode(charger.getMapCode());
            item.setWaypoint(charger.getRmfWaypoint());
            item.setRmfWaypoint(charger.getRmfWaypoint());
            item.setPointCode(charger.getPointCode());
            item.setStatus(charger.getStatus());
            item.setOccupiedBy(charger.getOccupiedBy());
            item.setReservedBy(charger.getReservedBy());
            item.setUpdatedAt(charger.getUpdatedAtMillis());
            chargerItems.add(item);
        }
        RuntimeSnapshotData.ChargerSummary chargerSummary = new RuntimeSnapshotData.ChargerSummary();
        chargerSummary.setTotal(chargers.size());
        chargerSummary.setAvailable(chargerAvailable);
        chargerSummary.setOccupied(chargerOccupied);
        chargerSummary.setError(chargerError);
        chargerSummary.setItems(chargerItems);

        RuntimeSnapshotData.Planning planning = new RuntimeSnapshotData.Planning();
        planning.setRobotCount(robots.size());
        planning.setAvailableRobotCount(robots.stream().filter(fleetStateMirror::isDispatchable).count());

        data.setFleets(new ArrayList<>(fleetAggregates.values()));
        data.setRobots(robotRows);
        data.setTasks(taskRows.size() > effectiveLimit
                ? taskRows.subList(0, effectiveLimit) : taskRows);
        data.setTaskTotal(taskRows.size());
        data.setTaskListLimit(effectiveLimit);
        data.setPlanning(planning);
        data.setChargers(chargerSummary);
        data.setComponents(List.of(
                new RuntimeSnapshotData.Component("scheduler-rest-api", "ok", "running"),
                new RuntimeSnapshotData.Component("rmf-core", "ok", "builtin kernel"),
                new RuntimeSnapshotData.Component("fleet-adapter", "ok", "builtin")));
        return data;
    }

    private RuntimeSnapshotData.FleetAggregate newFleetAggregate(String fleetName, String sceneCode) {
        RuntimeSnapshotData.FleetAggregate fleet = new RuntimeSnapshotData.FleetAggregate();
        fleet.setFleetName(fleetName);
        fleet.setSceneCode(sceneCode);
        fleet.setAdapterStatus("unknown");
        fleet.setRmfCoreStatus("unknown");
        return fleet;
    }

    private void incrementModeCount(RuntimeSnapshotData.FleetAggregate fleet, String mode) {
        switch (mode == null ? "unknown" : mode) {
            case "idle" -> fleet.setIdleCount(fleet.getIdleCount() + 1);
            case "running" -> fleet.setRunningCount(fleet.getRunningCount() + 1);
            case "charging" -> fleet.setChargingCount(fleet.getChargingCount() + 1);
            case "error", "unknown" -> fleet.setErrorCount(fleet.getErrorCount() + 1);
            default -> { }
        }
    }

    private PreSwitchCheckData.RobotSummary emptyRobotSummary() {
        PreSwitchCheckData.RobotSummary summary = new PreSwitchCheckData.RobotSummary();
        summary.setBusyRobots(List.of());
        return summary;
    }

    private PreSwitchCheckData.TaskSummary emptyTaskSummary() {
        PreSwitchCheckData.TaskSummary summary = new PreSwitchCheckData.TaskSummary();
        summary.setPendingTasks(List.of());
        return summary;
    }

    private void validateEndAction(String endAction) {
        if (endAction != null && !endAction.isBlank() && !VALID_END_ACTIONS.contains(endAction)) {
            throw SchedulerHttpException.badRequest(
                    "end_action must be one of " + VALID_END_ACTIONS + ", got '" + endAction + "'");
        }
    }

    private void validateEarliestStartTime(String earliestStartTime) {
        if (earliestStartTime == null || earliestStartTime.isBlank()) {
            return;
        }
        try {
            Long.parseLong(earliestStartTime);
        } catch (NumberFormatException e) {
            throw SchedulerHttpException.badRequest(
                    "earliest_start_time must be unix milliseconds in numeric string, got '"
                            + earliestStartTime + "'");
        }
    }

    private void validateFleetGroupConsistency(String fleetName, String robotGroup) {
        if (fleetName != null && !fleetName.isBlank()
                && robotGroup != null && !robotGroup.isBlank()
                && !fleetName.equals(robotGroup)) {
            throw SchedulerHttpException.badRequest(
                    "fleet_name and robot_group must match when both are provided: fleet_name ["
                            + fleetName + "] robot_group [" + robotGroup + "]");
        }
    }

    private void validateReturnHome(String robotCode, String navEndPoint, Map<String, Object> parameters) {
        Map<String, Object> params = parameters == null ? Map.of() : parameters;
        String homeWaypoint = str(params.get("home_waypoint"));
        String legacyHomeWaypoint = str(params.get("homeWaypoint"));
        if (homeWaypoint != null && legacyHomeWaypoint != null && !homeWaypoint.equals(legacyHomeWaypoint)) {
            throw SchedulerHttpException.conflict("return_home home_waypoint mismatch: parameters.home_waypoint ["
                    + homeWaypoint + "] does not match parameters.homeWaypoint [" + legacyHomeWaypoint + "]");
        }
        String requestedHome = homeWaypoint != null ? homeWaypoint : legacyHomeWaypoint;
        if (requestedHome != null && navEndPoint != null && !navEndPoint.isBlank()
                && !requestedHome.equals(navEndPoint)) {
            throw SchedulerHttpException.conflict("return_home home_waypoint mismatch for robot ["
                    + robotCode + "]: request [" + requestedHome + "], nav_end_point [" + navEndPoint + "]");
        }
        if (robotCode == null || robotCode.isBlank()) {
            throw SchedulerHttpException.badRequest("robot_code is required for return_home");
        }
        if ((requestedHome == null || requestedHome.isBlank())
                && (navEndPoint == null || navEndPoint.isBlank())) {
            throw SchedulerHttpException.badRequest(
                    "parameters.home_waypoint or nav_end_point is required for return_home");
        }
    }

    /** 目标车队组无任何机器人时快速失败（对齐 assignCharger 的 no charger is available 409 语义）。 */
    private void requireFleetRobots(String fleetName, String robotGroup) {
        String filter = fleetName != null && !fleetName.isBlank() ? fleetName : robotGroup;
        String fleetKey = filter == null || filter.isBlank() ? null : filter;
        if (fleetStateMirror.listByFleet(fleetKey).isEmpty()) {
            throw SchedulerHttpException.conflict(fleetKey == null
                    ? "no robot is visible to the scheduler; please check RMS fleet inventory "
                            + "and robot group assignment (group_no)"
                    : "no robot is registered in fleet group [" + fleetKey + "]; please check RMS "
                            + "robot group assignment (group_no) for this fleet");
        }
    }

    private TaskStatus resolveMirrorStatus(TaskStateEvent event) {
        TaskStatus status = TaskStatus.fromRaw(event.status());
        if (!status.isTerminal() && taskStateMirror.isStale(event)) {
            return TaskStatus.STALE;
        }
        return status;
    }

    private String resolveTaskMessage(TaskStateEvent event, TaskStatus status) {
        if (status == TaskStatus.STALE) {
            return "task state update timeout";
        }
        return null;
    }

    /** 受理入参聚合（goto-place / dispatch_task 收敛后的统一受理上下文）。 */
    private record DispatchAdmission(String category, String taskflowId, String taskId,
                                      String taskTemplateCode, String robotCode,
                                      String navStartPoint, String navEndPoint,
                                      Map<String, Object> parameters,
                                      String robotGroup, String fleetName) {
    }

    private DispatchData createDispatchRecord(DispatchAdmission admission) {
        synchronized (assignmentRegistry) {
            String category = admission.category();
            String taskflowId = admission.taskflowId();
            String taskId = admission.taskId();
            String robotCode = admission.robotCode();
            Map<String, Object> parameters = admission.parameters();
            // 自动分配准入检查（fail-fast）：车队组一台机器人都没注册属配置问题，秒级不会自愈，
            // 直接拒绝并提示检查 RMS，避免 60s 排队傻等；有机器人但忙碌/离线不拦截（走排队语义）
            if (robotCode == null || robotCode.isBlank()) {
                requireFleetRobots(admission.fleetName(), admission.robotGroup());
            }
            long now = System.currentTimeMillis();
            TaskRecord record = new TaskRecord();
            record.setSchedulerRequestId(UUID.randomUUID().toString());
            record.setBusinessTaskId(taskId);
            record.setCategory(category);
            record.setRobotCode(robotCode);
            record.setDispatchStatus(DispatchStatus.PUBLISHED);
            record.setMessage("任务已受理，正在等待调度方确认");
            // 原始请求报文镜像（对外契约字段名，任务列表"请求报文"列直接展示）
            Map<String, Object> requestPayload = new LinkedHashMap<>();
            requestPayload.put("task_id", taskId);
            if (taskflowId != null && !taskflowId.isBlank()) {
                requestPayload.put("taskflow_id", taskflowId);
            }
            if (admission.taskTemplateCode() != null && !admission.taskTemplateCode().isBlank()) {
                requestPayload.put("task_template_code", admission.taskTemplateCode());
            }
            requestPayload.put("task_template_type", category);
            if (admission.navStartPoint() != null && !admission.navStartPoint().isBlank()) {
                requestPayload.put("nav_start_point", admission.navStartPoint());
            }
            if (admission.navEndPoint() != null && !admission.navEndPoint().isBlank()) {
                requestPayload.put("nav_end_point", admission.navEndPoint());
            }
            if (robotCode != null && !robotCode.isBlank()) {
                requestPayload.put("robot_code", robotCode);
            }
            if (admission.robotGroup() != null && !admission.robotGroup().isBlank()) {
                requestPayload.put("robot_group", admission.robotGroup());
            }
            if (admission.fleetName() != null && !admission.fleetName().isBlank()) {
                requestPayload.put("fleet_name", admission.fleetName());
            }
            if (parameters != null && !parameters.isEmpty()) {
                requestPayload.put("parameters", parameters);
            }
            // 旧接口允许重复业务任务 ID；新流程显式启用后，才以该 ID 收敛网络重试。
            boolean idempotent = parameters != null && Boolean.TRUE.equals(parameters.get("idempotent"));
            Optional<TaskRecord> previous = idempotent
                    ? taskRecordRepository.findByBusinessTaskId(taskId) : Optional.empty();
            if (previous.isPresent()) {
                TaskRecord existing = previous.get();
                if (!Objects.equals(existing.getPayload(), requestPayload)) {
                    throw SchedulerHttpException.conflict("task_id already exists with a different request");
                }
                DispatchData replay = buildDispatchData(existing);
                TaskStatusData status = buildStatusResponse(existing);
                replay.setTaskStatus(status.getTaskStatus());
                replay.setDispatchStatus(status.getDispatchStatus());
                replay.setRmfResponseReceived(status.isRmfResponseReceived());
                replay.setTaskStateReceived(status.isTaskStateReceived());
                replay.setExecutionFinal(status.isExecutionFinal());
                replay.setMessage(status.getMessage());
                return replay;
            }
            if (robotCode != null && !robotCode.isBlank()) {
                assignmentRegistry.assertCanUse(robotCode, taskflowId);
            }
            // 任务受理即所有权心跳（业务流有活动 → 租约续期）
            assignmentRegistry.touch(taskflowId);
            TaskGoal goal = buildGoal(admission.category(), taskId, admission.taskTemplateCode(),
                    admission.navStartPoint(), admission.navEndPoint(), taskflowId, parameters, robotCode);
            record.setPayload(requestPayload);
            record.setCreatedAtMillis(now);
            record.setUpdatedAtMillis(now);
            taskRecordRepository.save(record);
            // 提交内核执行：指定机器人直接执行；无 robot_code 走自动分配（等待可用机器人）
            try {
                if (robotCode != null && !robotCode.isBlank()) {
                    executionEngine.submit(record, robotCode, goal);
                } else {
                    executionEngine.submitForAutoAssign(record, goal, admission.fleetName(), admission.robotGroup());
                }
            } catch (RuntimeException failure) {
                // 落库后受理失败不能留下永久 published；保留失败记录供相同请求重试查询。
                record.setAbandoned(true);
                record.setArchivedAtMillis(System.currentTimeMillis());
                record.setUpdatedAtMillis(System.currentTimeMillis());
                record.setMessage("内核受理失败: " + failure.getMessage());
                taskRecordRepository.update(record);
                throw failure;
            }
            return buildDispatchData(record);
        }
    }

    /**
     * 任务类别 → 执行目标（新版架构：调度只管移动，一律纯导航到位即完成）。
     * 质检/充电启动等 start-activity 业务动作由上层应用直连 RMS 下发，调度不再代发；
     * 引擎 action 执行阶段代码保留但本方法不再构造带 action 的目标（旧架构废弃）。
     */
    private TaskGoal buildGoal(String category, String businessTaskId, String taskTemplateCode,
                               String navStartPoint, String navEndPoint,
                               String taskflowId, Map<String, Object> parameters, String robotCode) {
        Map<String, Object> params = new java.util.HashMap<>(parameters == null ? Map.of() : parameters);
        // RMS 要求命令 description 携带 task_id（body_task_id），缺失会被拒绝
        params.putIfAbsent("task_id", businessTaskId);
        // 顶层 taskflow_id 注入透传（上层应用编排对账）；模板类字段不注入——
        // 移动命令不带业务模板（真机强校验未下发模板会拒绝 navigate），模板由上层 start-activity 自带
        params.remove("task_template_code");
        if (taskflowId != null && !taskflowId.isBlank()) {
            params.putIfAbsent("taskflow_id", taskflowId);
        }
        String goalWaypoint = null;
        switch (category) {
            case TaskCategories.GO_TO_PLACE -> goalWaypoint = navEndPoint;
            case TaskCategories.RETURN_HOME -> goalWaypoint = str(params.get("home_waypoint")) != null
                    ? str(params.get("home_waypoint")) : navEndPoint;
            case TaskCategories.QUALITY_INSPECTION -> goalWaypoint = navEndPoint;
            case TaskCategories.CHARGE -> {
                // 任务流充电契约：目标充电位在 nav_start_point（历史命名）；兼容 charger_waypoint 参数
                // 与 nav_end_point。目标不可解析（机器人侧 SLAM 目标名如 Goal_uX0Ef）→ 充电位分配器自动选桩
                goalWaypoint = str(params.get("charger_waypoint")) != null
                        ? str(params.get("charger_waypoint"))
                        : (navStartPoint != null && !navStartPoint.isBlank() ? navStartPoint : navEndPoint);
                if (!isWaypointResolvable(goalWaypoint) && robotCode != null && !robotCode.isBlank()) {
                    String allocated = chargerPool.allocate(robotCode, null, null, null)
                            .map(ChargerInfo::getRmfWaypoint)
                            .orElse(null);
                    if (allocated != null) {
                        log.info("充电目标不可解析，已自动分配充电位: robot={} 原目标={} 分配={}",
                                robotCode, goalWaypoint, allocated);
                        goalWaypoint = allocated;
                        params.put("charger_waypoint", allocated);
                    }
                }
            }
            case TaskCategories.SWAP_BATTERY -> goalWaypoint = navEndPoint;
            case TaskCategories.PAUSE_TASK, TaskCategories.RESUME_TASK -> {
                // 新版架构：纯控制类任务无导航无动作，立即完成（暂停/恢复由上层应用直连 RMS）
            }
            default -> {
                // cache_task_context 等无导航无动作：立即完成
            }
        }
        // 停靠等待点（parameters.end_point / endAction）：到位后让出作业点，导航至停靠点等待
        String standby = str(params.get("end_point"));
        if (standby == null) {
            standby = str(params.get("endPoint"));
        }
        // 新版架构：action/label 恒为 null（纯移动），引擎不再发 start-activity
        return new TaskGoal(category, null, goalWaypoint, null, null, standby, params);
    }

    /** 目标点在当前地图可解析（id 或 name；无图视为不可解析）。 */
    private boolean isWaypointResolvable(String waypointId) {
        if (waypointId == null || waypointId.isBlank()) {
            return false;
        }
        return mapManager.activeGraph()
                .filter(graph -> graph.isLoaded())
                .flatMap(graph -> graph.waypointByIdOrName(mapManager.activeFloorId().orElse(null), waypointId))
                .isPresent();
    }

    /**
     * 任务类别目标点类型约束（受理即拒 fail-fast，不入队不傻等）：
     * 质检目标必须是作业点(workstation)，充电目标必须是充电位(charge)。
     * 充电目标不可解析（空/机器人侧 SLAM 目标名）不在此拦截——执行引擎自动选桩兜底。
     */
    private void validateTargetPointType(String category, String navStartPoint, String navEndPoint,
                                         Map<String, Object> parameters) {
        com.zioneer.robotscheduler.core.map.WaypointType required = switch (category) {
            case TaskCategories.QUALITY_INSPECTION -> com.zioneer.robotscheduler.core.map.WaypointType.WORKSTATION;
            case TaskCategories.CHARGE -> com.zioneer.robotscheduler.core.map.WaypointType.CHARGE;
            default -> null;
        };
        if (required == null) {
            return;
        }
        String target = navEndPoint;
        if (TaskCategories.CHARGE.equals(category)) {
            String chargerWaypoint = parameters == null ? null : str(parameters.get("charger_waypoint"));
            target = chargerWaypoint != null ? chargerWaypoint
                    : (navStartPoint != null && !navStartPoint.isBlank() ? navStartPoint : navEndPoint);
        }
        if (target == null || target.isBlank()) {
            return;
        }
        var graph = mapManager.activeGraph().filter(g -> g.isLoaded()).orElse(null);
        if (graph == null) {
            return;
        }
        var waypoint = graph.waypointByIdOrName(mapManager.activeFloorId().orElse(null), target);
        if (waypoint.isEmpty()) {
            if (TaskCategories.CHARGE.equals(category)) {
                return;
            }
            throw SchedulerHttpException.badRequest("质检目标点不存在或不是作业点: " + target
                    + "（质检目标必须为 workstation 类型点位，请检查地图点位配置）");
        }
        if (waypoint.get().getType() != required) {
            String requiredZh = required == com.zioneer.robotscheduler.core.map.WaypointType.WORKSTATION
                    ? "作业点(workstation)" : "充电位(charge)";
            String actual = waypoint.get().getType() == null ? "未知"
                    : waypoint.get().getType().wireName();
            throw SchedulerHttpException.badRequest("目标点类型不匹配: 任务类别 " + category
                    + " 要求" + requiredZh + "，点 " + target + " 实际类型为 " + actual);
        }
    }

    private Optional<TaskRecord> locateRecord(String taskId, String rmfTaskId, String robotCode) {
        if (taskId != null && !taskId.isBlank()) {
            return taskRecordRepository.findByBusinessTaskId(taskId);
        }
        if (rmfTaskId != null && !rmfTaskId.isBlank()) {
            return taskRecordRepository.findByRmfTaskId(rmfTaskId);
        }
        if (robotCode != null && !robotCode.isBlank()) {
            // 按 robot_code 定位：取最近若干条记录，跳过镜像中已终态的任务（含已取消完成的旧任务）
            for (TaskRecord candidate : taskRecordRepository.findRecentByRobotCode(robotCode, 5)) {
                String kernelTaskId = candidate.getRmfTaskId();
                if (kernelTaskId == null) {
                    // 从未受理：返回让 stopTask 走 409 语义
                    return Optional.of(candidate);
                }
                boolean terminal = taskStateMirror.find(kernelTaskId)
                        .map(event -> TaskStatus.fromRaw(event.status()).isTerminal())
                        .orElse(false);
                if (!terminal) {
                    return Optional.of(candidate);
                }
            }
            return Optional.empty();
        }
        throw SchedulerHttpException.badRequest("one of task_id / rmf_task_id / robot_code is required");
    }

    /** dispatch data 结构（对齐 build_dispatch_task_data）。 */
    private DispatchData buildDispatchData(TaskRecord record) {
        DispatchData data = new DispatchData();
        data.setSchedulerRequestId(record.getSchedulerRequestId());
        data.setBusinessTaskId(record.getBusinessTaskId());
        data.setRmfTaskId(record.getRmfTaskId());
        data.setTaskStatus("queued");
        data.setDispatchStatus(record.getDispatchStatus().wireName());
        data.setRmfResponseReceived(record.getDispatchStatus() != DispatchStatus.PUBLISHED);
        data.setTaskStateReceived(false);
        data.setExecutionFinal(false);
        data.setMessage(record.getMessage());
        data.setCreatedAt(record.getCreatedAtMillis());
        return data;
    }

    private TaskStatusData buildStatusResponse(TaskRecord record) {
        // abandoned 记录（超龄放弃）在查询时呈现为终态 failed（旧栈：abandoned 行不再出现在活跃列表）
        if (record.isAbandoned()) {
            TaskStatusData data = new TaskStatusData();
            data.setTaskId(record.getBusinessTaskId());
            data.setBusinessTaskId(record.getBusinessTaskId());
            data.setSchedulerRequestId(record.getSchedulerRequestId());
            data.setRmfTaskId(record.getRmfTaskId());
            data.setTaskStatus(TaskStatus.FAILED.wireName());
            data.setDispatchStatus(record.getDispatchStatus().wireName());
            data.setRmfResponseReceived(record.getDispatchStatus() != DispatchStatus.PUBLISHED);
            data.setTaskStateReceived(false);
            data.setExecutionFinal(true);
            data.setMessage("任务长时间未收到调度确认，已放弃");
            data.setRaw(new TaskStatusData.RawStatusData());
            data.setUpdatedAt(record.getUpdatedAtMillis());
            return data;
        }
        Optional<TaskStateEvent> state = record.getRmfTaskId() == null
                ? Optional.empty()
                : taskStateMirror.find(record.getRmfTaskId());
        TaskStatus status;
        String message = record.getMessage();
        if (state.isPresent()) {
            status = TaskStatus.fromRaw(state.get().status());
            // 内核实时消息优先（等待交通/导航分段失败原因等）：受理时写入的 record.message
            // 执行期间不更新，直接回给上层会以"正在等待调度方确认"掩盖真实失败原因
            String liveMessage = state.get().message();
            if (liveMessage != null && !liveMessage.isBlank()) {
                message = liveMessage;
            }
        } else if (record.getDispatchStatus() == DispatchStatus.CANCEL_REQUESTED) {
            status = TaskStatus.CANCEL_REQUESTED;
        } else if (record.getDispatchStatus() == DispatchStatus.PUBLISHED && record.getRmfTaskId() == null
                && System.currentTimeMillis() - record.getCreatedAtMillis()
                > (long) (SchedulerConstants.DEFAULT_RESPONSE_TIMEOUT_SECONDS * 1000)) {
            status = TaskStatus.FAILED;
            message = "调度方长时间未确认任务，已标记失败";
        } else {
            status = TaskStatus.QUEUED;
        }
        TaskStatusData.RawStatusData raw = new TaskStatusData.RawStatusData();
        raw.setTaskState(state.map(this::toTaskStateJson).orElse(null));
        raw.setRmfResponse(record.getResponse());
        raw.setCancelResponse(null);

        TaskStatusData data = new TaskStatusData();
        data.setTaskId(record.getBusinessTaskId());
        data.setBusinessTaskId(record.getBusinessTaskId());
        data.setSchedulerRequestId(record.getSchedulerRequestId());
        data.setRmfTaskId(record.getRmfTaskId());
        data.setRobotCode(record.getRobotCode());
        // 分配透明化：自动分配任务的评分明细（ETA/电量惩罚/总分，最新事件 detail 携带）
        state.map(event -> event.detail() == null ? null : event.detail().get("assignment_trace"))
                .ifPresent(trace -> data.setAssignmentTrace(trace));
        state.map(TaskStateEvent::message)
                .filter(msg -> msg != null && msg.contains("自动分配给"))
                .ifPresent(msg -> data.setAssignmentSummary(msg));
        data.setTaskStatus(status.wireName());
        data.setDispatchStatus(record.getDispatchStatus().wireName());
        data.setRmfResponseReceived(record.getDispatchStatus() != DispatchStatus.PUBLISHED);
        data.setTaskStateReceived(state.isPresent());
        data.setExecutionFinal(status.isTerminal());
        data.setMessage(message);
        data.setRaw(raw);
        data.setUpdatedAt(record.getUpdatedAtMillis());
        return data;
    }

    private StopTaskData buildStopResponse(TaskRecord record) {
        StopTaskData data = new StopTaskData();
        data.setTaskId(record.getBusinessTaskId());
        data.setRobotCode(record.getRobotCode());
        data.setSchedulerRequestId(record.getSchedulerRequestId());
        data.setRmfTaskId(record.getRmfTaskId());
        data.setStopRequestId(record.getCancelRequest() == null ? null
                : str(record.getCancelRequest().get("stop_request_id")));
        data.setTaskStatus("cancel_requested");
        data.setDispatchStatus(record.getDispatchStatus().wireName());
        data.setRmfResponseReceived(record.getDispatchStatus() != DispatchStatus.PUBLISHED);
        data.setTaskStateReceived(false);
        data.setExecutionFinal(false);
        data.setMessage(record.getMessage());
        return data;
    }

    private TaskStateData toTaskStateJson(TaskStateEvent event) {
        TaskStateData json = new TaskStateData();
        json.setBooking(new TaskStateData.BookingRef(event.taskId()));
        json.setStatus(event.status());
        json.setCategory(event.category());
        if (event.detail() != null && !event.detail().isEmpty()) {
            json.setDetail(event.detail());
        }
        if (event.cancellation() != null) {
            json.setCancellation(event.cancellation());
        }
        if (event.assignedRobotName() != null || event.assignedFleet() != null) {
            json.setAssignedTo(new TaskStateData.Assignee(event.assignedRobotName(), event.assignedFleet()));
        }
        json.setUpdatedAt(event.emittedAtMillis());
        return json;
    }

    private String str(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }
}
