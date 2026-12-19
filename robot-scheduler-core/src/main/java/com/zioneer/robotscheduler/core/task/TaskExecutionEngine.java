package com.zioneer.robotscheduler.core.task;

import com.zioneer.robotscheduler.core.fleet.TaskAssignmentRegistry;
import com.zioneer.robotscheduler.core.fleet.RobotAvailabilityService;
import com.zioneer.robotscheduler.core.fleet.RobotCommandExecutor;
import com.zioneer.robotscheduler.core.fleet.RobotPose;
import com.zioneer.robotscheduler.common.scheduler.task.TaskCategories;
import com.zioneer.robotscheduler.core.fleet.RobotSnapshot;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.map.MapSnapshot;
import com.zioneer.robotscheduler.core.routing.NavigationGraph;
import com.zioneer.robotscheduler.core.routing.NavigationRoute;
import com.zioneer.robotscheduler.core.routing.GeometryUtil;
import com.zioneer.robotscheduler.core.map.WaypointMetadata;
import com.zioneer.robotscheduler.core.repository.TaskRecord;
import com.zioneer.robotscheduler.core.traffic.TrafficRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 内核任务执行引擎：受理 → 排队（per-robot 串行）→ 执行（导航 + 动作）→ 终态事件。
 *
 * <p>事件契约（SchedulerEventBus → TaskStateMirror）：
 * queued（受理，含 schedulerRequestId 回填记录）→ underway → completed / failed；
 * 取消：执行中任务 = completed + cancellation 标记 + 机器人 stop（fork 语义）；排队任务 = canceled。</p>
 *
 * <p>执行策略（对齐旧栈）：
 * 机器人就绪等待（dispatchable，30s 上限）→ 交通占用（整路径 tryAcquire，失败重试 3 次）→
 * 导航（只发目标点，回执等待超时 = ETA*2 + 60s）→ 动作（回执等待默认 300s，参数 action_timeout_seconds 覆盖）→
 * 终态后释放交通占用。</p>
 */
@Slf4j
@Component
public class TaskExecutionEngine {

    /** 机器人就绪等待上限（秒，测试可注入缩短）。 */
    long robotReadyTimeoutSeconds = 30;

    /** 交通占用重试次数与间隔。 */
    private static final int TRAFFIC_RETRY_TIMES = 3;
    private static final long TRAFFIC_RETRY_INTERVAL_SECONDS = 2;

    /** 交通等待上限（秒）：冲突时持续等待资源释放，超时才判失败。 */
    private static final long TRAFFIC_WAIT_LIMIT_SECONDS = 300;

    /** 交通等待过程事件间隔（毫秒）：8s < 状态 TTL 10s——等待中的任务保持"活跃"判定，
     *  不再被误标 stale（30s 间隔会让交通等待任务在两次事件之间全部显示 stale，压测实测误导排障）。
     *  性能：100 台全堵 = 12.5 事件/s = 12.5 次小行 upsert/s，可忽略。 */
    private static final long TRAFFIC_WAIT_EVENT_INTERVAL_MILLIS = 8_000;

    /** 仅用于识别数值上相同的姿态，不作为实际导航的到位精度或拓扑吸附阈值。 */
    private static final double POSE_EQUALITY_EPSILON = 1e-6;

    /** 导航回执超时基础值（秒，测试可注入缩短；兼作段超时余量）。 */
    long navigationTimeoutBaseSeconds = 60;

    /** 段超时估算的保守速度（m/s，测试可注入放大以缩短超时）。 */
    double segmentConservativeSpeedMps = 0.2;

    /** 实际到点位置误差上限为 20cm。 */
    private static final double ARRIVAL_TOLERANCE_METERS = 0.2;
    /** 终点偏差 WARN 阈值（超过记观测事件但不卡任务，RMF 信任回执模式）。 */
    private static final double FINAL_ARRIVAL_TOLERANCE_METERS = 0.3;
    /** 终点地图错位止损阈值（11-28 真实事故特征：名字对坐标错导致停错位置 2.5m+）。 */
    private static final double FINAL_MAP_SUSPECT_METERS = 3.0;
    private static final long ARRIVAL_MAX_STATE_AGE_MILLIS = 8000;

    /** 成功回执后等待位置确认，默认最多约 10 秒；期间不释放后续交通占用。 */
    int arrivalConfirmAttempts = 11;

    /** 到达偏差复核采样间隔（毫秒，对齐状态轮询 1Hz；测试可注入缩短）。 */
    long arrivalConfirmIntervalMillis = 1000;

    /** 动作回执默认超时（秒，测试可注入缩短）。 */
    long actionTimeoutDefaultSeconds = 300;

    private final TaskAssignmentRegistry assignmentRegistry;
    private final RobotAvailabilityService availability;
    private final RobotCommandExecutor commandExecutor;
    private final TrafficRegistry trafficRegistry;
    private final MapManager mapManager;
    private final com.zioneer.robotscheduler.core.fleet.FleetStateMirror fleetStateMirror;
    private final com.zioneer.robotscheduler.core.event.SchedulerEventBus eventBus;
    private final com.zioneer.robotscheduler.core.assign.TaskAssigner taskAssigner;
    private final com.zioneer.robotscheduler.core.assign.TaskAssignProperties assignProperties;
    private final com.zioneer.robotscheduler.core.traffic.WaitIntentRegistry waitIntents;
    private final com.zioneer.robotscheduler.core.traffic.ActiveRouteRegistry routeRegistry;
    private final com.zioneer.robotscheduler.core.fleet.RobotEventMonitor eventMonitor;
    private final com.zioneer.robotscheduler.core.traffic.TrafficWindowProperties windowProperties;

    /** 每机器人执行信号量（同机任务串行）。 */
    private final Map<String, Semaphore> robotSemaphores = new ConcurrentHashMap<>();

    /** kernelTaskId → 执行状态（取消判定用）。 */
    private final Map<String, KernelTaskState> taskStates = new ConcurrentHashMap<>();

    /** 死锁退让标记（robotCode → 原因）：DeadlockMonitor 选 victim 后写入，等待循环消费后失败止损。 */
    private final Map<String, String> deadlockVictims = new ConcurrentHashMap<>();

    /** 死锁监控（可选注入：rolling/full-route 均可用；未注入时无解环，保持纯检测模式）。 */
    private volatile com.zioneer.robotscheduler.core.traffic.DeadlockMonitor deadlockMonitor;

    public void setDeadlockMonitor(com.zioneer.robotscheduler.core.traffic.DeadlockMonitor monitor) {
        this.deadlockMonitor = monitor;
        if (monitor != null) {
            monitor.setVictimSink((robot, reason) -> {
                KernelTaskState state = latestRunningStateOf(robot);
                if (state == null) {
                    return false;
                }
                deadlockVictims.put(robot, reason);
                return true;
            });
            monitor.setRemainingDistance(this::remainingRouteMeters);
        }
    }

    /** 机器人当前执行中任务状态（victim 标记落点；无执行中任务返回 null——环已自然解开）。 */
    private KernelTaskState latestRunningStateOf(String robotCode) {
        return taskStates.values().stream()
                .filter(s -> robotCode.equals(s.robotCode()) && s.phase() == ExecutionPhase.RUNNING)
                .findFirst().orElse(null);
    }

    /** 剩余路线长度估算（victim 选择依据；非执行中或无路线返回 null）。 */
    private Double remainingRouteMeters(String robotCode) {
        KernelTaskState state = latestRunningStateOf(robotCode);
        if (state == null) {
            return null;
        }
        List<String> route = state.routeWaypointIds();
        if (route == null || route.size() < 2) {
            return null;
        }
        var graph = state.mapBinding.snapshot().map(MapSnapshot::graph).orElse(null);
        if (graph == null || !graph.isLoaded()) {
            return null;
        }
        String floorId = state.mapBinding.snapshot().map(MapSnapshot::defaultFloorId).orElse(null);
        double total = 0;
        for (int i = 0; i < route.size() - 1; i++) {
            var from = graph.waypoint(floorId, route.get(i)).orElse(null);
            var to = graph.waypoint(floorId, route.get(i + 1)).orElse(null);
            if (from == null || to == null) {
                return null;
            }
            total += Math.hypot(to.getX() - from.getX(), to.getY() - from.getY());
        }
        return total;
    }

    /** 等待自动分配的任务（无 robot_code 的 dispatch 请求）。 */
    private final Map<String, PendingAssignment> pendingAssignments = new ConcurrentHashMap<>();

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public TaskExecutionEngine(RobotCommandExecutor commandExecutor, TrafficRegistry trafficRegistry,
                               MapManager mapManager,
                               com.zioneer.robotscheduler.core.fleet.FleetStateMirror fleetStateMirror,
                               com.zioneer.robotscheduler.core.event.SchedulerEventBus eventBus,
                               com.zioneer.robotscheduler.core.assign.TaskAssigner taskAssigner,
                               com.zioneer.robotscheduler.core.assign.TaskAssignProperties assignProperties,
                               com.zioneer.robotscheduler.core.traffic.WaitIntentRegistry waitIntents,
                               com.zioneer.robotscheduler.core.traffic.ActiveRouteRegistry routeRegistry,
                               com.zioneer.robotscheduler.core.fleet.RobotEventMonitor eventMonitor,
                               TaskAssignmentRegistry assignmentRegistry,
                               RobotAvailabilityService availability,
                               com.zioneer.robotscheduler.core.traffic.TrafficWindowProperties windowProperties) {
        this.assignmentRegistry = assignmentRegistry;
        this.availability = availability;
        this.commandExecutor = commandExecutor;
        this.trafficRegistry = trafficRegistry;
        this.mapManager = mapManager;
        this.fleetStateMirror = fleetStateMirror;
        this.eventBus = eventBus;
        this.taskAssigner = taskAssigner;
        this.assignProperties = assignProperties;
        this.waitIntents = waitIntents;
        this.routeRegistry = routeRegistry;
        this.eventMonitor = eventMonitor;
        this.windowProperties = windowProperties;
        // 对向威胁资格：只有正在移动的机器人的 claim 才构成对向（等待车没在动，不算威胁）
        routeRegistry.setRobotMovingPredicate(robot -> fleetStateMirror.list().stream()
                .filter(r -> robot != null && robot.equals(r.getRobotCode()))
                .findFirst().map(r -> "running".equals(r.getMode())).orElse(false));
    }

    /**
     * 受理任务：生成内核任务 ID，发布 queued 事件（异步），返回 kernelTaskId（即对外 rmf_task_id）。
     */
    public String submit(TaskRecord record, String robotCode, TaskGoal goal) {
        String kernelTaskId = generateKernelTaskId(record);
        String owner = record.getPayload() == null || record.getPayload().get("taskflow_id") == null
                ? null : String.valueOf(record.getPayload().get("taskflow_id"));
        if (owner != null && owner.isBlank()) owner = null;
        assignmentRegistry.registerTask(kernelTaskId, robotCode, owner);
        taskStates.put(kernelTaskId, new KernelTaskState(record.getSchedulerRequestId(), robotCode,
                goal, ExecutionPhase.QUEUED, mapManager.bindTask()));
        // queued 事件异步发布：保证 dispatch 响应先以 published 语义返回（旧栈回执链路行为）
        try {
            executor.submit(() -> {
                try {
                    // 乱序防护：虚拟线程调度滞后时任务可能已被取消回收，晚到的 queued 不再发布
                    if (taskStates.get(kernelTaskId) == null) {
                        return;
                    }
                    publishState(kernelTaskId, "queued", record, robotCode, goal, null);
                    execute(kernelTaskId);
                } finally {
                    retireTask(kernelTaskId);
                }
            });
        } catch (RuntimeException e) {
            retireTask(kernelTaskId);
            throw e;
        }
        return kernelTaskId;
    }

    /**
     * 受理自动分配任务（无指定机器人）：登记 pending 队列并立即尝试分配；
     * 无可用机器人时保持排队（AssignmentScanner 周期重试，超时 failed）。
     */
    public String submitForAutoAssign(TaskRecord record, TaskGoal goal, String fleetName, String robotGroup) {
        String kernelTaskId = generateKernelTaskId(record);
        String owner = record.getPayload() == null || record.getPayload().get("taskflow_id") == null
                ? null : String.valueOf(record.getPayload().get("taskflow_id"));
        if (owner != null && owner.isBlank()) owner = null;
        assignmentRegistry.registerTask(kernelTaskId, null, owner);
        taskStates.put(kernelTaskId, new KernelTaskState(record.getSchedulerRequestId(), null,
                goal, ExecutionPhase.QUEUED, mapManager.bindTask()));
        long deadline = System.currentTimeMillis() + assignProperties.getAssignmentTimeoutSeconds() * 1000;
        pendingAssignments.put(kernelTaskId, new PendingAssignment(kernelTaskId, record, goal,
                fleetName, robotGroup, deadline));
        try {
            executor.submit(() -> {
                try {
                    // 乱序防护：分配/取消可能先于本虚拟线程执行，已回收的任务不再发 queued
                    if (taskStates.get(kernelTaskId) == null) {
                        return;
                    }
                    publishState(kernelTaskId, "queued", record, null, goal, null);
                } catch (RuntimeException e) {
                    pendingAssignments.remove(kernelTaskId);
                    retireTask(kernelTaskId);
                    throw e;
                }
            });
            tryAssignOnce(kernelTaskId);
        } catch (RuntimeException e) {
            pendingAssignments.remove(kernelTaskId);
            retireTask(kernelTaskId);
            throw e;
        }
        return kernelTaskId;
    }

    /**
     * 自动分配扫描（周期 5s）：重试 pending 任务分配；超时发布 failed。
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 5000)
    public void retryPendingAssignments() {
        long now = System.currentTimeMillis();
        for (PendingAssignment pending : pendingAssignments.values()) {
            KernelTaskState state = taskStates.get(pending.kernelTaskId());
            if (state == null) {
                // 已取消
                pendingAssignments.remove(pending.kernelTaskId());
                continue;
            }
            if (now > pending.deadlineMillis()) {
                pendingAssignments.remove(pending.kernelTaskId());
                retireTask(pending.kernelTaskId());
                publishRaw(pending.kernelTaskId(), pending.record(), null, pending.goal(),
                        "failed", null, "自动分配超时：无可用机器人在 "
                                + assignProperties.getAssignmentTimeoutSeconds() + "s 内");
                log.warn("自动分配超时失败: task={} 无可用机器人在 {}s 内",
                        pending.kernelTaskId(), assignProperties.getAssignmentTimeoutSeconds());
                continue;
            }
            tryAssignOnce(pending.kernelTaskId());
        }
    }

    private void tryAssignOnce(String kernelTaskId) {
        PendingAssignment pending = pendingAssignments.get(kernelTaskId);
        if (pending == null) {
            return;
        }
        var decision = taskAssigner.selectWithTrace(pending.goal(), pending.fleetName(), pending.robotGroup(),
                assignmentRegistry.taskOwner(kernelTaskId));
        if (decision.selected().isEmpty()) {
            return;
        }
        String robotCode = decision.selected().get().robotCode();
        if (!assignmentRegistry.assignTask(kernelTaskId, robotCode)) return;
        if (!pendingAssignments.remove(kernelTaskId, pending)) return;
        KernelTaskState state = taskStates.get(kernelTaskId);
        if (state == null) {
            return;
        }
        state.assignRobot(robotCode);
        state.setAssignmentTrace(decision.traceJson());
        log.info("任务自动分配: task={} robot={} score={}", kernelTaskId, robotCode, decision.summary());
        // 分配透明化：发布带评分明细的 queued 事件（robot 已定，等待就绪）
        publishRaw(kernelTaskId, pending.record(), robotCode, pending.goal(), "queued",
                null, decision.summary(), Map.of("assignment_trace", decision.traceJson()));
        // 立即占用机器人：同步置 running（不等下一帧状态刷新），
        // 防止并发提交的后续任务因 mode 仍为 idle 而堆给同一台；
        // 不动 dispatchable（执行链路 waitForRobotReady 依赖它，FleetManager 帧刷新会正常维护）。
        // 写时复制：经镜像原子更新（update 内部改副本），不原地改已发布实例
        fleetStateMirror.update(robotCode, prev -> {
            if (prev == null) {
                return null;
            }
            prev.setMode("running");
            return prev;
        });
        try {
            executor.submit(() -> execute(kernelTaskId));
        } catch (RuntimeException e) {
            retireTask(kernelTaskId);
            throw e;
        }
    }

    /**
     * 取消任务：排队中 → canceled；执行中 → 机器人 stop + completed + cancellation（fork 语义）；
     * 内核态不存在（调度重启丢失的孤儿记录）→ 止损取消（发 stop + 发布终态，避免记录永久挂起）。
     */
    public boolean cancel(String kernelTaskId, TaskRecord record, String robotCode, String reason) {
        KernelTaskState state = taskStates.get(kernelTaskId);
        if (state == null) {
            // 区分两种 state==null：①正常终态已 retire（幂等返回，不触发孤儿止损）②调度重启丢失（真孤儿）。
            // 不区分会把已终态任务误标"孤儿取消"——覆盖真实失败原因（如到点确认失败）并给空闲机器人重复发 stop。
            Long retiredAt = retiredTerminalTasks.get(kernelTaskId);
            if (retiredAt != null) {
                log.info("任务已是终态（{} 前完成），取消请求幂等返回: task={}",
                        java.time.Instant.ofEpochMilli(retiredAt), kernelTaskId);
                return false;
            }
            return cancelOrphan(kernelTaskId, record, robotCode, reason);
        }
        if (state.phase() == ExecutionPhase.DONE) {
            return false;
        }
        pendingAssignments.remove(kernelTaskId);
        // 原子判定"仍在排队"并标记取消：与执行线程的 QUEUED→RUNNING 转移互斥，
        // 防止 cancel 走排队分支的同时执行线程已进入执行（那时必须走停止止损分支）
        if (state.cancelFromQueue()) {
            retireTask(kernelTaskId);
            publishRaw(kernelTaskId, record, robotCode, state.goal(), "canceled", null, "排队任务取消");
            log.info("排队任务已取消: task={} robot={}", kernelTaskId, robotCode);
            return true;
        }
        // 执行中：标记取消，执行线程在下个检查点停止
        state.markCanceled();
        routeRegistry.clear(robotCode);
        if (robotCode != null) {
            retainAndStop(robotCode, "执行中任务取消");
        }
        Map<String, Object> cancellation = new LinkedHashMap<>();
        cancellation.put("labels", List.of("source=robot_scheduler", "reason=" + (reason == null ? "unspecified" : reason)));
        publishRaw(kernelTaskId, record, robotCode, state.goal(), "completed", cancellation, "任务取消（fork 语义）",
                terminalDetail(state, Map.of()));
        log.info("执行中任务已取消（fork 语义 completed+cancellation）: task={} robot={}", kernelTaskId, robotCode);
        retireTask(kernelTaskId);
        return true;
    }

    /**
     * 孤儿任务取消：调度重启导致内核态丢失、DB 记录仍挂非终态（表现：取消请求永远 cancel_requested）。
     * 机器人侧若有残留任务一并 stop 止损（stop 不带 body_task_id，本体无任务时 RMS 回 task not found，无害）。
     */
    private boolean cancelOrphan(String kernelTaskId, TaskRecord record, String robotCode, String reason) {
        String robot = robotCode != null && !robotCode.isBlank() ? robotCode
                : (record == null ? null : record.getRobotCode());
        if (robot != null && !robot.isBlank()) {
            Object owner = record == null || record.getPayload() == null ? null : record.getPayload().get("taskflow_id");
            assignmentRegistry.assertCanStopOrphan(robot, owner == null ? null : String.valueOf(owner));
            retainAndStop(robot, "任务取消（孤儿止损）");
        }
        Map<String, Object> cancellation = new LinkedHashMap<>();
        cancellation.put("labels", List.of("source=robot_scheduler",
                "reason=" + (reason == null ? "unspecified" : reason)));
        publishRaw(kernelTaskId, record, robot, null, "completed", cancellation,
                "任务取消（调度重启后孤儿任务，fork 语义）");
        log.info("孤儿任务已取消（内核态已随重启丢失，仅记录止损）: task={} robot={}", kernelTaskId, robot);
        return true;
    }

    /**
     * 地图切换批量取消排队任务（切图门禁收敛：只有移动中机器人挡切图）。
     * 仅取消仍处 QUEUED 相位的任务——未获得路线租约、未下发任何运动指令，机器人 0 损失；
     * 执行中任务不受影响（切图排空等待其自然完成）。
     *
     * <p>可在 MapManager 激活临界区内调用：准入绑定（bindTask）与激活同监视器串行，
     * 遍历期间不会有新任务准入；QUEUED→RUNNING 转移由 {@link KernelTaskState#cancelFromQueue}
     * 原子裁决，输给转移的任务视为执行中，交给门禁/排空处理。</p>
     *
     * @param reason 终态 message（如"地图已切换到 xxx，旧地图排队任务取消"）
     * @return 被取消的任务 ID 列表（审计）
     */
    public List<String> cancelQueuedTasksForMapSwitch(String reason) {
        List<String> canceled = new java.util.ArrayList<>();
        for (var entry : taskStates.entrySet()) {
            KernelTaskState state = entry.getValue();
            if (state.phase() != ExecutionPhase.QUEUED) continue;
            pendingAssignments.remove(entry.getKey());
            if (!state.cancelFromQueue()) continue;
            retireTask(entry.getKey());
            publishRaw(entry.getKey(), null, state.robotCode(), state.goal(), "canceled", null, reason);
            canceled.add(entry.getKey());
        }
        if (!canceled.isEmpty()) {
            log.info("地图切换排队任务批量取消（{} 个）: {}", canceled.size(), reason);
        }
        return canceled;
    }

    /** 普通常见异常的统一收口：冻结预约、停止旧命令并禁派，后续由状态帧接管。 */
    private void retainAndStop(String robotCode, String reason) {
        boolean first;
        try {
            first = trafficRegistry.retainUntilStopped(robotCode, reason);
        } catch (RuntimeException failure) {
            // 持久化实现已冻结本进程占用；仍尝试停止，但不能因写盘异常跳过任务终态收口。
            first = true;
            log.error("冻结占用持久化失败，继续停止止损: robot_code={}", robotCode, failure);
        }
        fleetStateMirror.update(robotCode, prev -> {
            if (prev == null) {
                return null;
            }
            prev.setDispatchable(false);
            return prev;
        });
        commandExecutor.abandon(robotCode, reason);
        if (!first) return;
        // null bodyTaskId 表示停止当前任务，避免未知业务任务 ID 导致 RMS 拒绝。
        if (commandExecutor.stop(new RobotCommandExecutor.StopSpec(robotCode, 0, null)) == com.zioneer.robotscheduler.core.fleet.RobotCmdResult.SUCCESS) {
            try {
                trafficRegistry.markStopAccepted(robotCode);
            } catch (RuntimeException failure) {
                log.error("停止接受状态持久化失败，保持等待停止确认: robot_code={}", robotCode, failure);
            }
        }
        log.warn("保留交通占用，等待停止确认: robot={} reason={}", robotCode, reason);
    }

    /** 已终态任务登记（内核态 retire 时间戳）：区分"正常终态清理"与"重启孤儿"，防取消误触发孤儿止损。 */
    private final Map<String, Long> retiredTerminalTasks = new ConcurrentHashMap<>();

    private void retireTask(String kernelTaskId) {
        KernelTaskState removed = taskStates.remove(kernelTaskId);
        retiredTerminalTasks.put(kernelTaskId, System.currentTimeMillis());
        if (retiredTerminalTasks.size() > 4096) {
            retiredTerminalTasks.entrySet().removeIf(e ->
                    System.currentTimeMillis() - e.getValue() > 2 * 3600_000L);
        }
        if (removed != null) {
            waitIntents.clear(removed.robotCode(), kernelTaskId);
            removed.retire();
            synchronized (removed) {
                if (!removed.executionActive) assignmentRegistry.finishTask(kernelTaskId);
            }
        }
    }

    private void execute(String kernelTaskId) {
        KernelTaskState state = taskStates.get(kernelTaskId);
        if (state == null || !state.beginExecution()) {
            return;
        }
        try {
            executeBoundTask(kernelTaskId, state);
        } finally {
            retireTask(kernelTaskId);
            waitIntents.clear(state.robotCode(), kernelTaskId);
            state.finishExecution();
            try {
                assignmentRegistry.finishTask(kernelTaskId);
            } catch (RuntimeException failure) {
                retainAndStop(state.robotCode(), "执行结束登记未持久化，等待停止确认");
                log.error("执行登记收口失败，保留资源并后台重试: robot_code={} task_id={}",
                        state.robotCode(), kernelTaskId, failure);
            }
        }
    }

    private void executeBoundTask(String kernelTaskId, KernelTaskState state) {
        String robotCode = state.robotCode();
        Semaphore semaphore = robotSemaphores.computeIfAbsent(robotCode, k -> new Semaphore(1));
        try {
            // 同机串行：排队等待期间任务保持 queued
            if (!semaphore.tryAcquire(robotReadyTimeoutSeconds * 3, TimeUnit.SECONDS)) {
                publishTerminal(kernelTaskId, state, "failed",
                        "机器人 " + robotCode + " 执行队列繁忙超时（同机排队任务过多）");
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            if (state.isCanceled() || taskStates.get(kernelTaskId) == null) {
                return;
            }
            // 确定性失败立即失败：不可见/停用/地图不一致三类原因 30s 内不会自愈，
            // 等待只会延长任务悬挂（还占着地图绑定阻塞切图），受理后直接带精确原因失败
            String deterministicReason = deterministicBlockReason(robotCode, state);
            if (deterministicReason != null) {
                publishTerminal(kernelTaskId, state, "failed",
                        "机器人 " + robotCode + " 不可派发（" + deterministicReason + "），立即失败（确定性原因不会自愈）");
                return;
            }
            boolean ready;
            try {
                ready = waitForRobotReady(kernelTaskId, robotCode, state);
            } catch (RuntimeException failure) {
                publishTerminal(kernelTaskId, state, "failed", "机器人执行登记未能持久化，请稍后重试");
                return;
            }
            if (!ready) {
                if (state.isCanceled()) {
                    return;
                }
                String reason = fleetStateMirror.list().stream()
                        .filter(r -> robotCode.equals(r.getRobotCode()))
                        .findFirst()
                        .map(r -> {
                            if (Boolean.TRUE.equals(r.getDecommissioned())) {
                                return "机器人已停用（decommissioned），不参与调度";
                            }
                            if (!r.isOnline()) {
                                return "机器人离线（状态帧超时，检查 RMS 连接）";
                            }
                            if (trafficRegistry.isAwaitingStop(robotCode)) {
                                return "停止确认中，交通占用保留";
                            }
                            // 确定性根因优先（配置级问题不会 30s 自愈）：
                            // mode=running 可能是本任务自身造成的（受理事件即置 running），不能当根因
                            String activeMap = state.mapBinding.snapshot().map(MapSnapshot::metadata)
                                    .map(m -> m.getMapName()).orElse(null);
                            if (activeMap != null && r.getSlamMapCode() != null
                                    && !activeMap.equals(r.getSlamMapCode())) {
                                return "机器人地图与调度不一致（机器人: " + r.getSlamMapCode()
                                        + " vs 调度: " + activeMap + "），已禁止派发";
                            }
                            if ("paused".equals(r.getMode()) || "error".equals(r.getMode())
                                    || "unknown".equals(r.getMode())) {
                                return "机器人状态异常（mode=" + r.getMode() + "）";
                            }
                            if ("charging".equals(r.getMode())) {
                                return "机器人充电中，暂不可派发";
                            }
                            if ("running".equals(r.getMode())) {
                                return "机器人忙碌（外部任务执行中/移动中）";
                            }
                            return "机器人离图（位置无法吸附到地图拓扑，临时不可派发；回到图上自动恢复）";
                        })
                        .orElse("机器人不可见（车队镜像无此机器人）");
                publishTerminal(kernelTaskId, state, "failed",
                        "机器人 " + robotCode + " 不可派发（"
                                + (assignmentRegistry.activeOperation(robotCode) == null ? reason : "外部作业未确认结束")
                                + "），等待超时");
                return;
            }
            // underway 事件保留分配评分明细（mirror 只存最新事件，trace 需随状态迁移携带）
            Map<String, Object> underwayDetail = state.assignmentTrace() == null
                    ? Map.of() : Map.of("assignment_trace", state.assignmentTrace());
            publishRaw(kernelTaskId, null, robotCode, state.goal(), "underway", null,
                    "开始执行", underwayDetail);
            state.markRunning();
            executeGoal(kernelTaskId, state, robotCode);
        } finally {
            semaphore.release();
        }
    }

    private void executeGoal(String kernelTaskId, KernelTaskState state, String robotCode) {
        TaskGoal goal = state.goal();
        try {
            if (goal.requiresNavigation()) {
                WaypointMetadata target = resolveWaypoint(state, goal);
                if (target == null) {
                    publishTerminal(kernelTaskId, state, "failed",
                            "目标点位不存在: " + goal.goalWaypointId());
                    return;
                }
                // 充电位被其他机器人驻留占用 → 自动改派最近空闲充电位（9 桩场景不该死等一桩 5 分钟）
                if (TaskCategories.CHARGE.equals(goal.category())) {
                    var swapped = swapChargeTargetIfBlocked(kernelTaskId, state, robotCode, goal, target);
                    if (swapped != null) {
                        goal = swapped;
                        target = resolveWaypoint(state, goal);
                    }
                }
                NavigationLease lease = acquireTraffic(kernelTaskId, state, robotCode, target);
                if (lease == null) {
                    if (state.isCanceled()) {
                        return;
                    }
                    // 精准失败原因：区分目标点被驻留占用 vs 路径资源长期被占
                    String blockedDetail = describeTrafficBlock(state, robotCode, target);
                    publishTerminal(kernelTaskId, state, "failed",
                            state.staticRouteUnreachable ? blockedDetail
                                    : "交通资源占用失败（等待 " + TRAFFIC_WAIT_LIMIT_SECONDS + "s 超时）: " + blockedDetail);
                    return;
                }
                // 活动路线登记（可视化数据源）+ 任务审计（终态事件 detail.route_waypoints）
                // 路线随整个任务存活（终态清除）：作业/充电阶段机器人仍坐在目标环上
                routeRegistry.register(robotCode, kernelTaskId, resolveFloorId(state, goal),
                        lease.routeWaypointIds(), boundGraph(state).orElse(null));
                state.setRouteWaypointIds(lease.routeWaypointIds());
                log.info("导航路线规划完成: robot_code={} task={} route={}", robotCode, kernelTaskId,
                        String.join(" -> ", lease.routeWaypointIds()));
                publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                        "导航路线已规划", withAssignmentTrace(state, Map.of()));
                boolean arrived = false;
                try {
                    arrived = navigateBySegments(kernelTaskId, state, robotCode, goal, lease, target);
                } finally {
                    // 终态原子切换：到达目标 → 释放租约同时登记终点驻留。
                    // 若先 releaseAll 再等状态帧（1Hz）登记驻留，中间存在幽灵窗口——
                    // 并发任务在窗口内拿到"空点"租约直达，与原地车辆物理叠车（压测实测 P4 双车同点）
                    if (arrived) {
                        trafficRegistry.releaseAllAndDwell(robotCode, target.getId());
                    } else {
                        if (state.navigationInFlight) retainAndStop(robotCode, "导航未确认完成");
                        trafficRegistry.releaseAll(robotCode);
                    }
                }
                if (!arrived) {
                    return;
                }
            }
            if (goal.requiresAction()) {
                long timeoutSeconds = actionTimeoutSeconds(goal);
                Map<String, Object> description = buildDescription(kernelTaskId, goal, null);
                // 充电前已在充的场景（任务发起时机器人就在桩上充电）：直接接管等待，
                // 不再发 start-activity（契约：本体仅认 start-activity 触发充电，is_charging=true
                // 只可能是任务前已在充；不在充电位上的 is_charging = 异常状态 → 止损）
                if (TaskCategories.CHARGE.equals(goal.category()) && isBodyCharging(robotCode)) {
                    if (!onChargeWaypoint(state, robotCode)) {
                        failPrematureCharging(kernelTaskId, state, robotCode, goal);
                        return;
                    }
                    completeByBodyAutoCharge(kernelTaskId, state, robotCode, goal, timeoutSeconds);
                    return;
                }
                // 动作阶段可见性：不发事件的话状态停留在最后一条导航消息（stale），看不出在等动作回执
                publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                        "开始" + zhAction(goal.action()) + "（回执等待最长 "
                                + (timeoutSeconds >= 3600 ? timeoutSeconds / 3600 + "h" : timeoutSeconds + "s") + "）",
                        withAssignmentTrace(state, Map.of()));
                RobotCommandExecutor.ActivitySpec activitySpec = new RobotCommandExecutor.ActivitySpec(
                        robotCode, goal.action(), goal.actionLabel(), description);
                RobotCommandExecutor.CommandHandle handle = commandExecutor.submitActivity(activitySpec);
                RobotCommandExecutor.CommandResult result = await(handle, timeoutSeconds,
                        kernelTaskId, robotCode, "动作 " + goal.action());
                // 本体忙拒绝恢复（动作命令同样可能撞在途任务）
                if (!result.completed() && isBodyBusyReject(result.detail())
                        && recoverFromBodyBusy(robotCode, "动作 " + goal.action(), result.detail())) {
                    handle = commandExecutor.submitActivity(activitySpec);
                    result = await(handle, timeoutSeconds,
                            kernelTaskId, robotCode, "动作(重试) " + goal.action());
                }
                Map<String, Object> extraDetail = new HashMap<>();
                if (result.receipt() != null && !result.receipt().isEmpty()) {
                    extraDetail.put("action_receipt", result.receipt());
                    // 质检结果提取（机器人回执 raw_result.data 里的业务数据）
                    Object rawResult = result.receipt().get("raw_result");
                    if (rawResult instanceof Map<?, ?> rawMap) {
                        Object data = rawMap.get("data");
                        if (data != null) {
                            extraDetail.put("inspection_result", data);
                        }
                    }
                }
                if (!result.completed()) {
                    if (state.isCanceled()) {
                        return;
                    }
                    if (result.receipt() == null) retainAndStop(robotCode, "业务动作未获得终态确认");
                    publishTerminal(kernelTaskId, state, "failed",
                            "业务动作未完成 [" + goal.action() + "]: " + safeDetail(result.detail()),
                            extraDetail);
                    return;
                }
                // 动作成功：若配置了停靠等待点（parameters.end_point），先让出作业点再完成
                if (goal.requiresStandby() && !state.isCanceled()) {
                    String standbyMsg = navigateToStandby(kernelTaskId, state, robotCode, goal);
                    if (standbyMsg == null) {
                        // 停靠失败：任务仍算完成（质检已成功），仅停靠段告警
                        extraDetail.put("standby_warning", "质检完成但停靠点导航失败");
                    } else {
                        extraDetail.put("standby_waypoint", goal.standbyWaypointId());
                    }
                }
                // 发布携带回执明细的 completed 事件（质检结果供上层/观测页读取）
                retireTask(kernelTaskId);
                routeRegistry.clear(robotCode);
                publishRaw(kernelTaskId, null, robotCode, goal, "completed", null,
                        "动作完成: " + goal.action()
                                + (extraDetail.containsKey("standby_waypoint")
                                        ? "，已停靠 " + extraDetail.get("standby_waypoint")
                                        : goal.requiresStandby() ? "，停靠未完成，请查看停靠告警" : ""),
                        terminalDetail(state, extraDetail));
                log.info("任务完成: task={} robot={} category={} receipt={}", kernelTaskId, robotCode,
                        goal.category(), result.receipt() == null ? "无" : "已携带");
                return;
            }
            if (state.isCanceled()) {
                return;
            }
            retireTask(kernelTaskId);
            routeRegistry.clear(robotCode);
            publishRaw(kernelTaskId, null, robotCode, goal, "completed", null, null,
                    terminalDetail(state, Map.of()));
            log.info("任务完成: task={} robot={} category={}", kernelTaskId, robotCode, goal.category());
        } catch (Exception e) {
            log.error("任务执行异常: task={} robot={}", kernelTaskId, robotCode, e);
            if (state.navigationInFlight) retainAndStop(robotCode, "导航执行异常");
            trafficRegistry.releaseAll(robotCode);
            routeRegistry.clear(robotCode);
            retireTask(kernelTaskId);
            // 兜底异常中文化（JGraphT 等三方异常对用户不友好）
            String friendlyMessage = e instanceof IllegalArgumentException
                    ? "路径规划异常（起点/终点不可用），请检查机器人位置与目标点位"
                    : "任务执行异常: " + e.getMessage();
            publishRaw(kernelTaskId, null, robotCode, goal, "failed", null, friendlyMessage,
                    terminalDetail(state, Map.of()));
        }
    }

    /**
     * 分段导航（对齐旧 RMF 行为）：按规划路径途经点逐段下发 navigate，
     * 每段到达后释放身后资源并继续下一段，直到最终目标点。
     * 长路径拆段可规避机器人导航栈的单次目标过远问题。
     *
     * @return true 表示已到达最终目标点；false 表示失败/取消（终态已发布或由取消链路发布）
     */
    private boolean navigateBySegments(String kernelTaskId, KernelTaskState state, String robotCode,
                                       TaskGoal goal, NavigationLease lease, WaypointMetadata target) {
        String floorId = resolveFloorId(state, goal);
        // 路径途经点（含起点）；无图/吸附失败时退化为单段直达
        List<String> routeWaypoints = lease.routeWaypointIds().isEmpty()
                ? List.of(target.getId())
                : lease.routeWaypointIds();
        // 吸附到目标拓扑点不等于本体已到位；零边路线仍下发最终坐标和朝向，等待真实完成回执。
        if (routeWaypoints.size() == 1) {
            RobotSnapshot snapshot = fleetStateMirror.list().stream()
                    .filter(robot -> robotCode.equals(robot.getRobotCode())).findFirst().orElse(null);
            double yawDelta = snapshot == null ? Double.POSITIVE_INFINITY
                    : Math.atan2(Math.sin(snapshot.getYaw() - target.getTheta()),
                            Math.cos(snapshot.getYaw() - target.getTheta()));
            boolean alreadyAtPose = validArrivalSnapshot(snapshot, 0)
                    && Math.hypot(snapshot.getX() - target.getX(), snapshot.getY() - target.getY())
                            < POSE_EQUALITY_EPSILON
                    && Math.abs(yawDelta) < POSE_EQUALITY_EPSILON;
            if (!alreadyAtPose) routeWaypoints = List.of(target.getId(), target.getId());
        }
        List<com.zioneer.robotscheduler.core.routing.NavigationRoute.Segment> segments =
                lease.segments();
        String currentWaypoint = routeWaypoints.get(0);
        int i = 1;
        while (i < routeWaypoints.size()) {
            if (state.isCanceled()) return false;
            String next = routeWaypoints.get(i);
            WaypointMetadata waypoint = boundGraph(state)
                    .flatMap(graph -> graph.waypoint(floorId, next))
                    .orElse(null);
            if (waypoint == null) {
                publishTerminal(kernelTaskId, state, "failed", "路径途经点不存在: " + next);
                return false;
            }
            Map<String, Object> description = buildDescription(kernelTaskId, goal, next,
                    // 充电任务全程不带模板标记：本体对带标记任务会自充且行为不稳定（收到即充/到点才充
                    // 两种表现），导航统一为纯移动；到位后走 start-activity 显式充电（旧栈验证过的契约）
                    !TaskCategories.CHARGE.equals(goal.category()));
            double timeoutSeconds = segmentTimeoutSeconds(segments, i - 1, waypoint, target);
            Double speedLimit = i - 1 < segments.size() ? segments.get(i - 1).maxSpeedMetersPerSecond()
                    : finalApproachSpeed(state, robotCode, waypoint);
            if (speedLimit <= 0) {
                publishTerminal(kernelTaskId, state, "failed", "目标点附近的最终导航穿越禁行区域，拒绝下发");
                return false;
            }
            if (i - 1 >= segments.size()) {
                timeoutSeconds = Math.max(timeoutSeconds, Math.hypot(latestRobotX(robotCode) - waypoint.getX(),
                        latestRobotY(robotCode) - waypoint.getY()) / speedLimit + navigationTimeoutBaseSeconds);
            }
            // B 线滚动窗口：本段必须已持有才可放行；未持有 → 段边界扩租（等待+超时改道）；
            // 已持有 → best-effort 前瞻扩展保持 K 段窗口
            if (isRollingWindow()) {
                String pendingSegmentId = i - 1 < segments.size() ? segments.get(i - 1).id() : null;
                if (pendingSegmentId != null
                        && !trafficRegistry.heldSegmentsOf(robotCode).contains(pendingSegmentId)) {
                    WindowGate gate = awaitWindowExtension(kernelTaskId, state, robotCode, goal,
                            currentWaypoint, next, pendingSegmentId, target);
                    if (gate.status() == GateStatus.FAIL) {
                        return false;
                    }
                    if (gate.status() == GateStatus.REROUTE) {
                        // 剩余路线替换为改道后缀（起点=当前位置），索引回卷从新路线第一段继续
                        routeWaypoints = gate.routeWaypoints();
                        segments = gate.segments();
                        currentWaypoint = routeWaypoints.get(0);
                        i = 1;
                        continue;
                    }
                } else {
                    extendLookahead(robotCode, routeWaypoints, segments, i);
                }
            }
            // 段前复检（动态冲突防护）：全路线租约申请时世界是旧的——申请后外部移动的车、
            // 失联僵尸车、新驻留的车可能落在"下一段终点/路段"上。发车前复核，被占则原地等待让行，
            // 防止按过期租约放车直接穿过别人的车身（压测实测：静止车停在途经点上被直接穿越）
            if (!awaitSegmentEntryClear(kernelTaskId, state, robotCode, currentWaypoint, next,
                    i - 1 < segments.size() ? segments.get(i - 1).id() : null)) {
                return false;
            }
            state.navigationInFlight = true;
            long commandIssuedAt = System.currentTimeMillis();
            RobotCommandExecutor.NavigationSpec navigationSpec = new RobotCommandExecutor.NavigationSpec(
                    robotCode, floorId, new RobotPose(waypoint.getX(), waypoint.getY(), waypoint.getTheta()),
                    speedLimit, description);
            RobotCommandExecutor.CommandHandle handle = commandExecutor.submitNavigation(navigationSpec);
            RobotCommandExecutor.CommandResult result = awaitChargeAware(handle, timeoutSeconds,
                    kernelTaskId, robotCode, "导航段 " + currentWaypoint + "->" + next, state);
            // 本体忙拒绝恢复：stop 清除卡死的在途任务后重试一次（真机任务完成不自动关闭的场景）
            if (!result.completed() && isBodyBusyReject(result.detail())
                    && recoverFromBodyBusy(robotCode, "导航段 " + currentWaypoint + "->" + next, result.detail())) {
                commandIssuedAt = System.currentTimeMillis();
                handle = commandExecutor.submitNavigation(navigationSpec);
                result = awaitChargeAware(handle, timeoutSeconds,
                        kernelTaskId, robotCode, "导航段(重试) " + currentWaypoint + "->" + next, state);
            }
            // 本体自动充电兜底接管（兼容路径）：部分本体到位后自行开始充电（is_charging=true，回执不再来），
            // 检测到时若已在充电位上则跳过剩余导航段，交给动作阶段接管等待。
            // 防御：不在充电位上的 is_charging = 本体提前自充（未校验点位类型）→ 止损
            if (TaskCategories.CHARGE.equals(goal.category()) && isBodyCharging(robotCode)) {
                if (!onChargeWaypoint(state, robotCode)) {
                    failPrematureCharging(kernelTaskId, state, robotCode, goal);
                    return false;
                }
                publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                        "本体已自动开始充电，调度接管充电阶段（剩余导航段跳过）",
                        withAssignmentTrace(state, Map.of()));
                return true;
            }
            if (!result.completed()) {
                if (state.isCanceled()) {
                    return false;
                }
                retainAndStop(robotCode, "导航分段未确认完成");
                publishTerminal(kernelTaskId, state, "failed",
                        "导航分段未完成 [" + currentWaypoint + "->" + next + "]: "
                                + safeDetail(result.detail()));
                return false;
            }
            if (state.isCanceled()) {
                return false;
            }
            boolean finalLeg = i >= routeWaypoints.size() - 1;
            // RMF 成熟做法：信任回执（机器人 nav 栈自身保证到点精度，如 nav2 xy_goal_tolerance 0.12m）。
            // 途经点不做几何闸门（RMF 无此概念，位姿上报滞后不再制造误判失败）；
            // 终点偏差纯观测（RMF 完全信任回执模式）：不设任何距离闸门——
            // 回执成功即到达，偏差只记 WARN 事件供排障（位姿上报滞后/里程计漂移不再造成误判失败）。
            // 地图不一致由 MAP_MISMATCH 检查在派发前拦截（11-28 事故防线）。
            if (finalLeg) {
                double deviation = confirmArrivalDeviation(robotCode, waypoint, kernelTaskId, next,
                        commandIssuedAt, state, FINAL_ARRIVAL_TOLERANCE_METERS);
                if (state.isCanceled()) return false;
                if (Double.isFinite(deviation) && deviation > FINAL_ARRIVAL_TOLERANCE_METERS) {
                    boolean suspect = deviation > FINAL_MAP_SUSPECT_METERS;
                    String message = suspect
                            ? String.format("到达 %s 偏差 %.2fm（回执成功，疑似位姿漂移——回执为准继续，请核查机器人定位）",
                                    next, deviation)
                            : String.format("到达 %s 偏差 %.2fm（回执成功，信任回执继续）", next, deviation);
                    log.warn("到达偏差超精度容差（信任回执继续）: task={} robot={} waypoint={} deviation={}m suspect={}",
                            kernelTaskId, robotCode, next, String.format("%.2f", deviation), suspect);
                    publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                            message, withAssignmentTrace(state, Map.of()));
                    if (suspect && eventMonitor != null) {
                        eventMonitor.onArrivalDrift(robotCode, String.format(
                                "任务 %s 终点 %s 到达偏差 %.2fm（回执成功，位姿漂移观测）",
                                kernelTaskId, next, deviation));
                    }
                }
            }
            state.navigationInFlight = false;
            // 到达本段终点：释放已走过的路径段 + 身后途经点（交通资源渐进释放）
            if (segments != null && i - 1 < segments.size()) {
                trafficRegistry.releaseSegments(robotCode, List.of(segments.get(i - 1).id()));
            }
            // 零边路线的起点就是目标，目标预约须保留到 releaseAllAndDwell 原子接续物理驻留。
            if (!currentWaypoint.equals(next)) trafficRegistry.releaseBehind(robotCode, currentWaypoint);
            routeRegistry.advance(robotCode, next);
            // 分段进度事件（可观测：每段到达即更新；携带分配评分保持 trace 可见）
            publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                    String.format("导航进度 %d/%d：已到达 %s", i, routeWaypoints.size() - 1, next),
                    withAssignmentTrace(state, Map.of()));
            currentWaypoint = next;
            i++;
        }
        return true;
    }

    /**
     * 滚动窗口段边界扩租：下一段未持有时原地等待（2s 重试周期，8s 过程事件），
     * 等待期内对向冲突与资源占用都会被持续复检；超时则从当前位置绕行重规划，
     * 绕无可绕才失败止损——与整路线锁"等待即终点"不同，窗口模型下等待是过程态。
     */
    private WindowGate awaitWindowExtension(String kernelTaskId, KernelTaskState state, String robotCode,
                                            TaskGoal goal, String from, String to, String segmentId,
                                            WaypointMetadata target) {
        long limitSeconds = windowProperties.getExtendWaitSeconds();
        long deadline = System.currentTimeMillis() + limitSeconds * 1000;
        long startedAt = System.currentTimeMillis();
        long lastEventAt = 0;
        try {
            while (System.currentTimeMillis() < deadline) {
                if (state.isCanceled()) {
                    return WindowGate.FAIL;
                }
                if (consumeDeadlockVictim(kernelTaskId, state, robotCode)) {
                    return WindowGate.FAIL;
                }
                if (trafficRegistry.isAwaitingStop(robotCode)) {
                    publishTerminal(kernelTaskId, state, "failed", "机器人停止确认中，交通占用保留");
                    return WindowGate.FAIL;
                }
                // 最后一段的目标点被驻留（对方停在那里）：目标不可改，等待/改道都无收益
                if (to.equals(target.getId())) {
                    String dwellOwner = trafficRegistry.dwellOwner(to);
                    if (dwellOwner != null && !dwellOwner.equals(robotCode)) {
                        publishTerminal(kernelTaskId, state, "failed",
                                "目标点 " + to + " 被机器人 " + dwellOwner
                                        + " 驻留占用（对方静止不动），请重选目标或等待其离开");
                        return WindowGate.FAIL;
                    }
                    String leaseOwner = trafficRegistry.waypointOwnerOf(to);
                    if (leaseOwner != null && !leaseOwner.equals(robotCode)) {
                        // 临近锁的必然竞争场景：目标被对方任务租约持有（对方正在来的路上）。
                        // 等待有界（对方终态后必然让出）——不快速失败，让循环正常等；
                        // 但若对方路线已不含此目标（改道后残留锁），死等无意义——
                        // 等满扩租上限后改道判定会发现绕行也回不来，以精准原因失败
                        publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                                String.format("目标竞争: %s 正被 %s 的任务锁定（临近锁等待，已等 %ds）",
                                        to, leaseOwner, (System.currentTimeMillis() - startedAt) / 1000),
                                withAssignmentTrace(state, Map.of()));
                    }
                }
                waitIntents.record(robotCode, kernelTaskId, List.of(segmentId), Set.of(to));
                String opposing = routeRegistry.findOpposingRobot(robotCode, List.of(from, to));
                if (opposing == null && trafficRegistry.tryAcquire(robotCode, List.of(segmentId), Set.of(to),
                        Duration.ofMinutes(30))) {
                    waitIntents.clear(robotCode, kernelTaskId);
                    return WindowGate.CLEAR;
                }
                long now = System.currentTimeMillis();
                if (now - lastEventAt >= TRAFFIC_WAIT_EVENT_INTERVAL_MILLIS) {
                    lastEventAt = now;
                    String reason = opposing != null ? "对向机器人 " + opposing + " 行驶中（双向车道串行）"
                            : java.util.Objects.requireNonNullElse(describeWaitingOwners(robotCode),
                            "下一段被其他机器人占用");
                    publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                            String.format("窗口扩租等待: %s->%s（%s，已等 %ds / 上限 %ds）",
                                    from, to, reason, (now - startedAt) / 1000, limitSeconds),
                            withAssignmentTrace(state, Map.of()));
                }
                try {
                    TimeUnit.SECONDS.sleep(TRAFFIC_RETRY_INTERVAL_SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return WindowGate.FAIL;
                }
            }
            NavigationRoute reroute = planFromCurrent(state, robotCode, target);
            if (reroute == null) {
                String blocker = describeWaitingOwners(robotCode);
                publishTerminal(kernelTaskId, state, "failed",
                        String.format("窗口扩租超时: %s->%s 等待 %ds，且当前占用下无绕行路线%s", from, to,
                                limitSeconds, blocker == null ? "" : "（" + blocker + "）"));
                return WindowGate.FAIL;
            }
            return applyWindowReroute(kernelTaskId, state, robotCode, goal, target, reroute);
        } finally {
            waitIntents.clear(robotCode, kernelTaskId);
        }
    }

    /** 改道落地：释放废弃持有 → 新窗口申请 → claim 重注册；新窗口被抢（罕见）失败止损。 */
    private WindowGate applyWindowReroute(String kernelTaskId, KernelTaskState state, String robotCode,
                                          TaskGoal goal, WaypointMetadata target, NavigationRoute reroute) {
        Set<String> newSegments = reroute.segments().stream()
                .map(NavigationRouteSegmentIdMapper::id)
                .collect(java.util.stream.Collectors.toSet());
        Set<String> newWaypoints = new java.util.HashSet<>(reroute.waypointIds());
        newWaypoints.add(target.getId());
        List<String> abandonSegments = trafficRegistry.heldSegmentsOf(robotCode).stream()
                .filter(seg -> !newSegments.contains(seg)).toList();
        Set<String> abandonWaypoints = trafficRegistry.heldWaypointsOf(robotCode).stream()
                .filter(wp -> !newWaypoints.contains(wp))
                .collect(java.util.stream.Collectors.toSet());
        if (!abandonSegments.isEmpty() || !abandonWaypoints.isEmpty()) {
            trafficRegistry.releaseResources(robotCode, abandonSegments, abandonWaypoints);
        }
        List<String> segmentIds = reroute.segments().stream()
                .map(NavigationRouteSegmentIdMapper::id).toList();
        int window = Math.min(windowProperties.getWindowSegments(), segmentIds.size());
        List<String> windowWaypoints = reroute.waypointIds()
                .subList(0, Math.min(window + 1, reroute.waypointIds().size()));
        // 临近锁同初始窗口：目标随最后一段扩租进入租约，不提前锁
        Set<String> windowHolds = new java.util.HashSet<>(windowWaypoints);
        String opposing = routeRegistry.findOpposingRobot(robotCode, windowWaypoints);
        if (opposing != null || !trafficRegistry.tryAcquire(robotCode, segmentIds.subList(0, window),
                windowHolds, Duration.ofMinutes(30))) {
            String blocker = opposing != null ? "对向机器人 " + opposing
                    : java.util.Objects.requireNonNullElse(describeWaitingOwners(robotCode), "未知占用者");
            publishTerminal(kernelTaskId, state, "failed",
                    "扩租超时改道后新窗口仍被占（" + blocker + "），请稍后重试");
            return WindowGate.FAIL;
        }
        routeRegistry.register(robotCode, kernelTaskId, resolveFloorId(state, state.goal()),
                reroute.waypointIds());
        publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                String.format("扩租超时改道: 剩余路线重规划（新途经 %d 点）", reroute.waypointIds().size()),
                withAssignmentTrace(state, Map.of()));
        return new WindowGate(GateStatus.REROUTE, reroute.waypointIds(), reroute.segments());
    }

    /** 从机器人当前位置到目标的绕行规划（避开当前占用，排除自身）。无路/离图返回 null。 */
    private NavigationRoute planFromCurrent(KernelTaskState state, String robotCode, WaypointMetadata target) {
        var graph = boundGraph(state).orElse(null);
        if (graph == null || !graph.isLoaded()) {
            return null;
        }
        var attachment = graph.attach(resolveFloorId(state, state.goal()), latestRobotX(robotCode),
                latestRobotY(robotCode),
                com.zioneer.robotscheduler.common.scheduler.SchedulerConstants.MAX_MERGE_WAYPOINT_DISTANCE,
                com.zioneer.robotscheduler.common.scheduler.SchedulerConstants.MAX_MERGE_LANE_DISTANCE);
        List<NavigationGraph.StartOption> starts = graph.startOptionsFrom(resolveFloorId(state, state.goal()),
                attachment, latestRobotX(robotCode), latestRobotY(robotCode),
                assignProperties.getNavigationMaxSpeedMps());
        if (starts.isEmpty()) {
            return null;
        }
        var routeResult = graph.planFromStarts(resolveFloorId(state, state.goal()), starts, target.getId(),
                assignProperties.getNavigationMaxSpeedMps(),
                trafficRegistry.occupiedSegmentsExcluding(robotCode),
                trafficRegistry.occupiedWaypointsExcluding(robotCode));
        return routeResult.isEmpty() ? null : routeResult.get().route();
    }

    /** best-effort 前瞻扩展：保持"当前段 + 后方 K-1 段"窗口；对向/占用即停（下个边界再试）。 */
    private void extendLookahead(String robotCode, List<String> routeWaypoints,
                                 List<com.zioneer.robotscheduler.core.routing.NavigationRoute.Segment> segments,
                                 int currentWaypointIndex) {
        int currentSegIndex = currentWaypointIndex - 1;
        Set<String> held = trafficRegistry.heldSegmentsOf(robotCode);
        for (int ahead = currentSegIndex; ahead < segments.size()
                && ahead < currentSegIndex + windowProperties.getWindowSegments(); ahead++) {
            String segmentId = segments.get(ahead).id();
            if (held.contains(segmentId)) {
                continue;
            }
            String to = routeWaypoints.get(ahead + 1);
            if (routeRegistry.findOpposingRobot(robotCode,
                    List.of(routeWaypoints.get(ahead), to)) != null) {
                return;
            }
            if (!trafficRegistry.tryAcquire(robotCode, List.of(segmentId), Set.of(to),
                    Duration.ofMinutes(30))) {
                return;
            }
            held = trafficRegistry.heldSegmentsOf(robotCode);
        }
    }

    /** 段边界门控结果：CLEAR=本段已持有；REROUTE=改道（携带新剩余路线）；FAIL=终态已发布或取消。 */
    private enum GateStatus { CLEAR, REROUTE, FAIL }

    private record WindowGate(GateStatus status, List<String> routeWaypoints,
                              List<com.zioneer.robotscheduler.core.routing.NavigationRoute.Segment> segments) {
        static final WindowGate CLEAR = new WindowGate(GateStatus.CLEAR, null, null);
        static final WindowGate FAIL = new WindowGate(GateStatus.FAIL, null, null);
    }

    /** 零边路线也要遵守实际位置到目标之间的楼层限速及区域约束，不能直接使用全局最高速度。 */
    private double finalApproachSpeed(KernelTaskState state, String robotCode, WaypointMetadata target) {
        double speed = assignProperties.getNavigationMaxSpeedMps();
        String floorId = resolveFloorId(state, state.goal());
        var floor = state.mapBinding.snapshot().stream()
                .flatMap(snapshot -> snapshot.metadata().getFloors().stream())
                .filter(candidate -> floorId.equals(candidate.getFloorId()))
                .findFirst().orElse(null);
        if (floor == null) return speed;
        speed = Math.min(speed, floor.getDefaultMaxSpeed());
        for (var zone : floor.getZoneConstraints()) {
            if (GeometryUtil.segmentIntersectsPolygon(
                    latestRobotX(robotCode), latestRobotY(robotCode), target.getX(), target.getY(),
                    zone.getVertices())) {
                if ("forbidden".equals(zone.getType())) return 0;
                if (zone.getMaxSpeed() != null) speed = Math.min(speed, zone.getMaxSpeed());
            }
        }
        return speed;
    }

    /** 段级超时：段长/保守速度 + 基础余量，下限为基础超时。 */
    private double segmentTimeoutSeconds(List<com.zioneer.robotscheduler.core.routing.NavigationRoute.Segment> segments,
                                         int segmentIndex, WaypointMetadata waypoint, WaypointMetadata target) {
        double length = 0;
        double timeoutSpeed = segmentConservativeSpeedMps;
        if (segments != null && segmentIndex < segments.size()) {
            length = segments.get(segmentIndex).lengthMeters();
            // 限速可能低于保守巡航速度，超时预算不能短于按实际下发限速行驶的时间。
            timeoutSpeed = Math.min(timeoutSpeed, segments.get(segmentIndex).maxSpeedMetersPerSecond());
        } else {
            length = Math.hypot(waypoint.getX() - target.getX(), waypoint.getY() - target.getY());
        }
        return Math.max(navigationTimeoutBaseSeconds,
                length / timeoutSpeed + navigationTimeoutBaseSeconds);
    }

    /**
     * 本体自动充电接管完成路径：等待充电结束（is_charging 变 false = 充满/被停）或超时，
     * 不下发 start-activity（真机 charge 模板 body 任务自带自充语义，重复下发会被拒并误触 stop 防御）。
     */
    private void completeByBodyAutoCharge(String kernelTaskId, KernelTaskState state, String robotCode,
                                          TaskGoal goal, long timeoutSeconds) {
        publishRaw(kernelTaskId, null, robotCode, goal, "underway", null,
                "本体自动充电中，等待充电结束（最长 " + (timeoutSeconds >= 3600 ? timeoutSeconds / 3600 + "h" : timeoutSeconds + "s") + "）",
                withAssignmentTrace(state, Map.of()));
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000;
        while (System.currentTimeMillis() < deadline) {
            if (state.isCanceled()) {
                return;
            }
            if (!isBodyCharging(robotCode)) {
                break;
            }
            try {
                TimeUnit.SECONDS.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        retireTask(kernelTaskId);
        routeRegistry.clear(robotCode);
        Map<String, Object> detail = new HashMap<>();
        detail.put("body_auto_charge", true);
        publishRaw(kernelTaskId, null, robotCode, goal, "completed", null,
                "充电完成（本体自动充电，调度接管等待）", terminalDetail(state, detail));
        log.info("任务完成(本体自动充电): task={} robot={}", kernelTaskId, robotCode);
    }

    /** 动作中文名（状态事件文案）。 */
    private String zhAction(String action) {
        return switch (action == null ? "" : action) {
            case "charge" -> "充电";
            case "quality_inspection" -> "质检";
            case "swap_battery" -> "换电";
            case "pause_task" -> "暂停";
            case "resume_task" -> "恢复";
            default -> action == null ? "动作" : action;
        };
    }

    /** 本体忙拒绝识别（真机任务状态机卡死防御：任务完成/取消未自动关闭需 stop 清除）。 */
    private boolean isBodyBusyReject(String detail) {
        if (detail == null) {
            return false;
        }
        // 两种契约变体：中文"已有在途任务"[BODY_START_TASK_REJECTED]；
        // 英文"task_id in flight (status=idle), stop first"[BODY_ADD_TASK_REJECTED]（取消未清干净的残留任务）
        return detail.contains("已有在途任务")
                || detail.contains("BODY_START_TASK_REJECTED")
                || detail.contains("BODY_ADD_TASK_REJECTED")
                || detail.contains("task_id in flight")
                || detail.contains("stop first");
    }

    /** busy 拒绝恢复：stop 清除本体在途任务后等待其生效。 */
    private boolean recoverFromBodyBusy(String robotCode, String stage, String detail) {
        log.warn("本体忙拒绝，发送 stop 清除在途任务后重试: robot={} stage={} detail={}",
                robotCode, stage, detail);
        if (commandExecutor.stop(new RobotCommandExecutor.StopSpec(robotCode, 0, null)) != com.zioneer.robotscheduler.core.fleet.RobotCmdResult.SUCCESS) {
            retainAndStop(robotCode, "本体忙拒绝后停止请求失败");
            return false;
        }
        try {
            TimeUnit.MILLISECONDS.sleep(3000);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 本体充电中（管理接口 battery.is_charging，30s 缓存新鲜度）。 */
    private boolean isBodyCharging(String robotCode) {
        return fleetStateMirror.list().stream()
                .filter(r -> robotCode.equals(r.getRobotCode()))
                .findFirst()
                .map(r -> Boolean.TRUE.equals(r.getBodyCharging()))
                .orElse(false);
    }

    /** 自充接管必须处于本任务指定充电点 20cm 内，不能通过拓扑吸附绕过到点核验。 */
    private boolean onChargeWaypoint(KernelTaskState state, String robotCode) {
        WaypointMetadata target = resolveWaypoint(state, state.goal());
        return target != null && target.getType() == com.zioneer.robotscheduler.core.map.WaypointType.CHARGE
                && withinArrivalTolerance(arrivalDeviation(robotCode, target, 0));
    }

    /**
     * 本体提前充电止损：充电任务导航途中 is_charging=true 但机器人不在任何充电位上
     * （本体对模板任务自充时未校验点位类型）→ 停掉本体任务并快速失败，
     * 防止机器人在普通点上"假充电"占着机器人 1 小时。
     */
    private void failPrematureCharging(String kernelTaskId, KernelTaskState state, String robotCode,
                                       TaskGoal goal) {
        var target = resolveWaypoint(state, goal);
        double distance = target == null ? -1
                : Math.hypot(latestRobotX(robotCode) - target.getX(), latestRobotY(robotCode) - target.getY());
        String detail = String.format(
                "本体提前充电：当前位置不在任何充电位上（距充电目标 %s %.1fm），疑似本体对充电任务在导航段完成时自充且未校验点位类型，已停止本体任务，请检查本体充电逻辑",
                goal.goalWaypointId(), distance);
        log.warn("本体提前充电止损: task={} robot={} distance={}m", kernelTaskId, robotCode,
                String.format("%.1f", distance));
        commandExecutor.stop(new RobotCommandExecutor.StopSpec(robotCode, 0, null));
        publishTerminal(kernelTaskId, state, "failed", detail);
    }

    /**
     * 充电任务感知等待：分片轮询（0.5s），本体自动开始充电时立即返回（不必等命令超时才发现）。
     * 非充电任务退化为阻塞等待。
     */
    private RobotCommandExecutor.CommandResult awaitChargeAware(RobotCommandExecutor.CommandHandle handle,
                                                                 double timeoutSeconds, String kernelTaskId,
                                                                 String robotCode, String stage,
                                                                 KernelTaskState state) {
        if (!TaskCategories.CHARGE.equals(state.goal().category())) {
            return await(handle, timeoutSeconds, kernelTaskId, robotCode, stage);
        }
        long deadline = System.currentTimeMillis() + (long) (timeoutSeconds * 1000);
        while (System.currentTimeMillis() < deadline) {
            if (handle.future().isDone()) {
                return await(handle, 0.1, kernelTaskId, robotCode, stage);
            }
            if (isBodyCharging(robotCode)) {
                return RobotCommandExecutor.CommandResult.failed("BODY_AUTO_CHARGING");
            }
            try {
                TimeUnit.MILLISECONDS.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return RobotCommandExecutor.CommandResult.failed("命令等待被中断");
            }
        }
        return await(handle, 0.1, kernelTaskId, robotCode, stage);
    }

    private RobotCommandExecutor.CommandResult await(RobotCommandExecutor.CommandHandle handle,
                                                      double timeoutSeconds, String kernelTaskId,
                                                      String robotCode, String stage) {
        try {
            return handle.future().get((long) (timeoutSeconds * 1000), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            String detail = "命令等待超时 " + timeoutSeconds + "s（阶段: " + stage + "）";
            log.warn("命令等待超时: task={} robot={} stage={} timeout={}s",
                    kernelTaskId, robotCode, stage, timeoutSeconds);
            retainAndStop(robotCode, detail);
            return RobotCommandExecutor.CommandResult.failed(detail);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return RobotCommandExecutor.CommandResult.failed("命令等待被中断");
        } catch (java.util.concurrent.ExecutionException e) {
            return RobotCommandExecutor.CommandResult.failed("命令执行异常: " + e.getCause().getMessage());
        }
    }

    /**
     * 确定性不可派发预检：车队镜像不可见 / decommissioned 停用 / SLAM 地图与激活图不一致。
     * 这三类原因属于配置或人工操作问题，就绪等待的时限内不会自愈——立即失败并把精确原因透传上层。
     * 返回 null = 无确定性障碍（离线/停止确认/充电/忙碌/离图等瞬态原因仍走就绪等待）。
     */
    private String deterministicBlockReason(String robotCode, KernelTaskState state) {
        com.zioneer.robotscheduler.core.fleet.RobotSnapshot snapshot = fleetStateMirror.find(robotCode).orElse(null);
        if (snapshot == null) {
            return "机器人不可见（车队镜像无此机器人）";
        }
        if (Boolean.TRUE.equals(snapshot.getDecommissioned())) {
            return "机器人已停用（decommissioned），不参与调度";
        }
        String slamMapCode = snapshot.getSlamMapCode();
        if (slamMapCode != null && !slamMapCode.isBlank()) {
            String activeMap = state.mapBinding.snapshot().map(MapSnapshot::metadata)
                    .map(m -> m.getMapName()).orElse(null);
            if (activeMap != null && !activeMap.equals(slamMapCode)) {
                return "机器人地图与调度不一致（机器人: " + slamMapCode + " vs 调度: " + activeMap + "），已禁止派发";
            }
        }
        return null;
    }

    private boolean waitForRobotReady(String kernelTaskId, String robotCode, KernelTaskState state) {
        long deadline = System.currentTimeMillis() + robotReadyTimeoutSeconds * 1000;
        long externalDeadline = System.currentTimeMillis() + TRAFFIC_WAIT_LIMIT_SECONDS * 1000;
        long nextNotice = 0;
        while (System.currentTimeMillis() < deadline) {
            if (state.isCanceled()) {
                return false;
            }
            var external = assignmentRegistry.activeOperation(robotCode);
            if (external != null) {
                deadline = externalDeadline;
                long now = System.currentTimeMillis();
                if (now >= nextNotice) {
                    publishRaw(kernelTaskId, null, robotCode, state.goal(), "queued", null,
                            "等待外部作业结束: operation_id=" + external.operationId());
                    nextNotice = now + TRAFFIC_WAIT_EVENT_INTERVAL_MILLIS;
                }
            }
            RobotSnapshot snapshot = fleetStateMirror.list().stream()
                    .filter(robot -> robotCode.equals(robot.getRobotCode()))
                    .findFirst()
                    .orElse(null);
            if (snapshot != null && !trafficRegistry.isAwaitingStop(robotCode)
                    && availability.canExecute(snapshot, assignmentRegistry.taskOwner(kernelTaskId))) {
                if (assignmentRegistry.beginExecution(kernelTaskId)) return true;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** 充电位被其他机器人驻留占用时自动改派最近空闲充电位（返回 null = 维持原目标走等待语义）。 */
    private TaskGoal swapChargeTargetIfBlocked(String kernelTaskId, KernelTaskState state, String robotCode,
                                               TaskGoal goal, WaypointMetadata target) {
        String dwellOwner = dwellOwnerOf(target.getId());
        if (dwellOwner == null || dwellOwner.equals(robotCode)) {
            return null;
        }
        var graph = boundGraph(state).filter(g -> g.isLoaded()).orElse(null);
        if (graph == null) {
            return null;
        }
        String floorId = resolveFloorId(state, goal);
        java.util.Set<String> occupied = trafficRegistry.occupiedWaypointsExcluding(robotCode);
        WaypointMetadata best = null;
        double bestDist = Double.MAX_VALUE;
        double rx = latestRobotX(robotCode);
        double ry = latestRobotY(robotCode);
        for (var candidate : graph.waypointsByType(floorId,
                com.zioneer.robotscheduler.core.map.WaypointType.CHARGE)) {
            if (candidate.getId().equals(target.getId()) || occupied.contains(candidate.getId())) {
                continue;
            }
            double dist = Math.hypot(candidate.getX() - rx, candidate.getY() - ry);
            if (dist < bestDist) {
                best = candidate;
                bestDist = dist;
            }
        }
        if (best == null) {
            // 全部充电位被占：无桩可换，维持原目标走等待语义
            return null;
        }
        Map<String, Object> params = new HashMap<>(goal.parameters() == null ? Map.of() : goal.parameters());
        params.put("charger_waypoint", best.getId());
        TaskGoal swapped = new TaskGoal(goal.category(), goal.floorId(), best.getId(), goal.action(),
                goal.actionLabel(), goal.standbyWaypointId(), params);
        state.setGoal(swapped);
        log.info("充电位被驻留占用，自动改派: task={} robot={} {} 被 {} 占用 -> {}",
                kernelTaskId, robotCode, target.getId(), dwellOwner, best.getId());
        publishRaw(kernelTaskId, null, robotCode, swapped, "underway", null,
                "充电位 " + target.getId() + " 被 " + dwellOwner + " 驻留占用，自动改派最近空闲充电位 " + best.getId(),
                withAssignmentTrace(state, Map.of()));
        return swapped;
    }

    /** 从交通正本查询驻留占用者，内存与持久化实现保持相同的等待诊断语义。 */
    private String dwellOwnerOf(String waypointId) {
        return trafficRegistry.dwellOwner(waypointId);
    }

    /** 交通阻塞精准描述：机器人离图 / 目标点驻留占用者 / 目标点任务占用者 / 一般路径冲突。 */
    private String describeTrafficBlock(KernelTaskState state, String robotCode, WaypointMetadata target) {
        if (state.staticRouteUnreachable) {
            return "地图静态拓扑/方向/禁区约束下无路到达 " + target.getId() + "，不是机器人占用等待";
        }
        if (trafficRegistry.isAwaitingStop(robotCode)) return "机器人停止确认中，交通占用保留";
        // 离图优先标注（吸不上图时其余占用描述没有意义；路段中间不算离图）
        var graph = boundGraph(state).orElse(null);
        if (graph != null && graph.isLoaded()
                && !graph.attach(resolveFloorId(state, state.goal()), latestRobotX(robotCode), latestRobotY(robotCode),
                        com.zioneer.robotscheduler.common.scheduler.SchedulerConstants.MAX_MERGE_WAYPOINT_DISTANCE,
                        com.zioneer.robotscheduler.common.scheduler.SchedulerConstants.MAX_MERGE_LANE_DISTANCE)
                        .attached()) {
            return "机器人当前位置无法吸附到地图拓扑（离图），等待回到图上";
        }
        String blockers = describeWaitingOwners(robotCode);
        if (blockers != null) return blockers;
        return "目标点 " + target.getId() + " 或必经路径被其他机器人长期占用";
    }

    private String describeWaitingOwners(String robotCode) {
        var blockers = waitIntents.blockers(robotCode, trafficRegistry.occupationSnapshot());
        if (blockers.isEmpty()) return null;
        String description = blockers.stream().limit(4).map(blocker -> {
            String points = blocker.waypointIds().stream().sorted().limit(3)
                    .collect(java.util.stream.Collectors.joining(","));
            String segments = blocker.segmentIds().stream().sorted().limit(2)
                    .collect(java.util.stream.Collectors.joining(","));
            return blocker.robotCode() + " 占用" + (points.isEmpty() ? "" : "点[" + points + "]")
                    + (segments.isEmpty() ? "" : "路段[" + segments + "]");
        }).collect(java.util.stream.Collectors.joining("；"));
        return description + (blockers.size() > 4 ? "；另有 " + (blockers.size() - 4) + " 台阻塞机器人" : "");
    }

    private NavigationLease acquireTraffic(String kernelTaskId, KernelTaskState state, String robotCode,
                                           WaypointMetadata target) {
        try {
            // 持续等待模式（对齐旧栈"任务等资源"语义）：冲突时不快速失败，
            // 循环重试直到占用成功或等待上限（5 分钟，防死等）；
            // 周期等待事件（原因+进度，8s 间隔保持活跃判定），长等待不再黑箱
            long deadline = System.currentTimeMillis() + TRAFFIC_WAIT_LIMIT_SECONDS * 1000;
            long startedAt = System.currentTimeMillis();
            long lastEventAt = 0;
            while (System.currentTimeMillis() < deadline) {
                if (state.isCanceled()) {
                    return null;
                }
                if (consumeDeadlockVictim(kernelTaskId, state, robotCode)) {
                    return null;
                }
                NavigationLease lease = tryAcquireOnce(kernelTaskId, state, robotCode, target);
                if (lease != null) {
                    return lease;
                }
                if (state.staticRouteUnreachable) return null;
                if (state.targetDwellBlocker != null) {
                    // 目标被驻留（对方停在那里）：目标不可改，等待/改道都无收益，立即失败止损
                    publishTerminal(kernelTaskId, state, "failed",
                            "目标点 " + target.getId() + " 被机器人 " + state.targetDwellBlocker
                                    + " 驻留占用（对方静止不动），请重选目标或等待其离开");
                    return null;
                }
                long now = System.currentTimeMillis();
                if (now - lastEventAt >= TRAFFIC_WAIT_EVENT_INTERVAL_MILLIS) {
                    lastEventAt = now;
                    int capacity = windowProperties.getMaxConcurrentWindows();
                    boolean saturated = capacity > 0 && trafficRegistry.activeLeaseHolderCount() >= capacity;
                    String reason = saturated
                            ? String.format("路网饱和等待中（在场 %d/%d 台），排队不放行",
                                    trafficRegistry.activeLeaseHolderCount(), capacity)
                            : describeTrafficBlock(state, robotCode, target);
                    publishRaw(kernelTaskId, null, robotCode, state.goal(), "underway", null,
                            String.format("交通等待中: %s（已等待 %ds / 上限 %ds）",
                                    reason, (now - startedAt) / 1000, TRAFFIC_WAIT_LIMIT_SECONDS),
                            withAssignmentTrace(state, Map.of()));
                }
                try {
                    TimeUnit.SECONDS.sleep(TRAFFIC_RETRY_INTERVAL_SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            waitIntents.clear(robotCode, kernelTaskId);
            return null;
        } finally {
            waitIntents.clear(robotCode, kernelTaskId);
        }
    }

    /**
     * 段前复检：下一段终点/路段是否被其他机器人占用（活动路线或驻留）。
     * 租约申请与实际到达该段之间有时间差，期间外部移动/后到驻留的机器人可能已占道。
     * 被占 → 原地等待（周期事件可见）；清空 → 放行；超时 → 失败止损；取消 → 静默退出。
     *
     * @return true 可放行；false 不可放行（终态已发布或由取消链路发布）
     */
    private boolean awaitSegmentEntryClear(String kernelTaskId, KernelTaskState state, String robotCode,
                                           String fromWaypoint, String nextWaypoint, String segmentId) {
        long limitSeconds = isRollingWindow() ? windowProperties.getExtendWaitSeconds() : TRAFFIC_WAIT_LIMIT_SECONDS;
        try {
            long deadline = System.currentTimeMillis() + limitSeconds * 1000;
            long startedAt = System.currentTimeMillis();
            long lastEventAt = 0;
            while (System.currentTimeMillis() < deadline) {
                if (state.isCanceled()) return false;
                if (consumeDeadlockVictim(kernelTaskId, state, robotCode)) {
                    return false;
                }
                if (trafficRegistry.isAwaitingStop(robotCode)) {
                    publishTerminal(kernelTaskId, state, "failed", "机器人停止确认中，交通占用保留");
                    return false;
                }
                waitIntents.record(robotCode, kernelTaskId, segmentId == null ? List.of() : List.of(segmentId),
                        Set.of(nextWaypoint));
                String blocker = segmentEntryBlocker(robotCode, nextWaypoint, segmentId);
                if (blocker == null) {
                    return true;
                }
                if (state.isCanceled()) {
                    return false;
                }
                long now = System.currentTimeMillis();
                if (now - lastEventAt >= TRAFFIC_WAIT_EVENT_INTERVAL_MILLIS) {
                    lastEventAt = now;
                    publishRaw(kernelTaskId, null, robotCode, state.goal(), "underway", null,
                            String.format("段前让行等待: %s->%s 前方被占（%s，已等 %ds / 上限 %ds）",
                                    fromWaypoint, nextWaypoint, blocker,
                                    (now - startedAt) / 1000, limitSeconds),
                            withAssignmentTrace(state, Map.of()));
                }
                try {
                    TimeUnit.SECONDS.sleep(TRAFFIC_RETRY_INTERVAL_SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            String blocker = segmentEntryBlocker(robotCode, nextWaypoint, segmentId);
            publishTerminal(kernelTaskId, state, "failed",
                    String.format("段前复检超时: %s->%s 前方持续被占（%s，等待 %ds 超限）",
                            fromWaypoint, nextWaypoint, blocker == null ? "未知" : blocker,
                            limitSeconds));
            return false;
        } finally {
            waitIntents.clear(robotCode, kernelTaskId);
        }
    }

    /** 下一段终点/路段的占用途径：其他机器人活动路线（点/段租约）或驻留（点/段）。 */
    private String segmentEntryBlocker(String robotCode, String nextWaypoint, String segmentId) {
        String owners = describeWaitingOwners(robotCode);
        if (owners != null) return owners;
        if (trafficRegistry.occupiedWaypointsExcluding(robotCode).contains(nextWaypoint)) {
            return "点 " + nextWaypoint + " 被占用";
        }
        if (segmentId != null
                && trafficRegistry.occupiedSegmentsExcluding(robotCode).contains(segmentId)) {
            return "路段 " + segmentId + " 被占用";
        }
        return null;
    }

    private NavigationLease tryAcquireOnce(String kernelTaskId, KernelTaskState state, String robotCode,
                                             WaypointMetadata target) {
        state.staticRouteUnreachable = false;
        for (int attempt = 1; attempt <= TRAFFIC_RETRY_TIMES; attempt++) {
            var graph = boundGraph(state).orElse(null);
            if (graph == null || !graph.isLoaded()) {
                // 无图模式：只占用目标点位
                if (trafficRegistry.tryAcquire(robotCode, List.of(), Set.of(target.getId()),
                        Duration.ofMinutes(30))) {
                    waitIntents.clear(robotCode, kernelTaskId);
                    return NavigationLease.single(target.getId());
                }
                waitIntents.record(robotCode, kernelTaskId, List.of(), Set.of(target.getId()));
                continue;
            }
            var attachment = graph.attach(resolveFloorId(state, state.goal()), latestRobotX(robotCode), latestRobotY(robotCode),
                    com.zioneer.robotscheduler.common.scheduler.SchedulerConstants.MAX_MERGE_WAYPOINT_DISTANCE,
                    com.zioneer.robotscheduler.common.scheduler.SchedulerConstants.MAX_MERGE_LANE_DISTANCE);
            // 多起点规划：停在点上=单起点（驻留语义）；路段中间=两端点皆为候选
            // （接入代价+路线 ETA 取总代价最小），修复"就近端点起步、总路程反而更长"的回头路
            List<NavigationGraph.StartOption> starts = graph.startOptionsFrom(resolveFloorId(state, state.goal()),
                    attachment, latestRobotX(robotCode), latestRobotY(robotCode),
                    assignProperties.getNavigationMaxSpeedMps());
            if (starts.isEmpty()) {
                // 吸附失败（机器人离图/位置丢失）：不降级为单点租约——单段直发远目标
                // 既无交通占用（对向不避让）也可能撞机器人导航栈单次目标过远限制。
                // 返回 null 由外层等待重试（回到图上自动恢复），超时以精准原因失败
                waitIntents.clear(robotCode, kernelTaskId);
                return null;
            }
            var routeResult = graph.planFromStarts(resolveFloorId(state, state.goal()), starts, target.getId(),
                    assignProperties.getNavigationMaxSpeedMps(),
                    // 规划约束排除自身占用：机器人驻留在自家门口路段时，不能把直连边封死（绕路 bug 修复）
                    trafficRegistry.occupiedSegmentsExcluding(robotCode),
                    // 封锁点含静止机器人驻留点（场景：死端必经点被堵 → 无路可达 → 持续等待其离开）
                    trafficRegistry.occupiedWaypointsExcluding(robotCode));
            if (routeResult.isEmpty()) {
                // 仅用于诊断：忽略动态占用求一条静态候选路线，绝不下发或申请该路线。
                var candidate = graph.planFromStarts(resolveFloorId(state, state.goal()), starts, target.getId(),
                        assignProperties.getNavigationMaxSpeedMps(), Set.of(), Set.of());
                if (candidate.isEmpty()) {
                    state.staticRouteUnreachable = true;
                    waitIntents.clear(robotCode, kernelTaskId);
                    return null;
                }
                NavigationRoute candidateRoute = candidate.get().route();
                waitIntents.record(robotCode, kernelTaskId, candidateRoute.segments().stream()
                        .map(NavigationRouteSegmentIdMapper::id).toList(), Set.copyOf(candidateRoute.waypointIds()));
                continue;
            }
            NavigationRoute route = routeResult.get().route();
            List<String> segmentIds = route.segments().stream()
                    .map(NavigationRouteSegmentIdMapper::id)
                    .toList();
            if (isRollingWindow()) {
                return tryAcquireRollingWindow(kernelTaskId, state, robotCode, target, graph, route, segmentIds);
            }
            // 途经点全量持有（不只目标点）：路线租约必须覆盖全部途经点——
            // 否则其他机器人可以把"我的途经点"当目标申请成功，两车对同一交点汇合相撞；
            // 身后点随行进 releaseBehind 渐进释放，不会过度锁路
            if (trafficRegistry.tryAcquire(robotCode, segmentIds,
                    new java.util.HashSet<>(route.waypointIds()),
                    Duration.ofMinutes(30))) {
                waitIntents.clear(robotCode, kernelTaskId);
                return NavigationLease.ofRoute(route.waypointIds(), route.segments());
            }
            // 路线点和段都可能被占，检测时重新解析实际占用者。
            waitIntents.record(robotCode, kernelTaskId, segmentIds, Set.copyOf(route.waypointIds()));
            return null;
        }
        return null;
    }

    /**
     * 死锁 victim 标记消费：DeadlockMonitor 检测到循环等待并选定本机为退让方时，
     * 等待循环在重试周期消费标记 → 冻结占用 + 停止机器人 + 任务以死锁原因失败。
     * retainAndStop 是必须的：退让方机器人可能正停在窗口内（占用必须保留成物理障碍），
     * 等对方通过后停止确认自动收口转驻留；任务失败让上层重派新目标绕开死锁位置。
     *
     * @return true = 已发布失败终态（调用方立即退出等待）
     */
    private boolean consumeDeadlockVictim(String kernelTaskId, KernelTaskState state, String robotCode) {
        String reason = deadlockVictims.remove(robotCode);
        if (reason == null) {
            return false;
        }
        retainAndStop(robotCode, "死锁退让：" + reason);
        publishTerminal(kernelTaskId, state, "failed", reason);
        return true;
    }

    private boolean isRollingWindow() {
        return windowProperties.getAllocationMode()
                == com.zioneer.robotscheduler.core.traffic.TrafficWindowProperties.AllocationMode.ROLLING_WINDOW;
    }

    /**
     * 滚动窗口首次分配（B 线模型）：registry 只登记前 K 段窗口 + 目标点（提前锁定防白走），
     * 完整规划路线仍存入 lease（ETA/审计/可视化用），后续段随行进在段边界扩租。
     *
     * <p>目标点驻留预判：目标被其他机器人驻留（对方停在那里，目标不可改的前提下等待无期限）
     * → 置 dwellBlocker 由外层立即失败止损，不空耗等待；被任务租约持有（对方终态后必然让出）
     * → 维持等待重试语义。</p>
     *
     * <p>对向冲突预防：双向车道两车各持窗口从两端进入、中间相遇 = 无法倒车的对向死锁，
     * 必须在入场前按其他机器人的活动路线（claim）检测反向重叠——先派发者（claim 更早）先行，
     * 后到者不入场，由外层 acquireTraffic 循环重规划绕行或等待其通过。</p>
     */
    private NavigationLease tryAcquireRollingWindow(String kernelTaskId, KernelTaskState state, String robotCode,
                                                     WaypointMetadata target, NavigationGraph graph,
                                                     NavigationRoute route, List<String> segmentIds) {
        // 路网水位门（dispatcher 队列管理）：容量判定与租约登记同一临界区
        // （实测一秒 6 台凭同一旧计数同时入场击穿 12 上限——分离的 check-then-act 竞态）。
        // 充电任务豁免（低电车不排队防电量耗尽）传 0 容量。
        int capacity = TaskCategories.CHARGE.equals(state.goal().category())
                ? 0 : windowProperties.getMaxConcurrentWindows();
        String dwellOwner = trafficRegistry.dwellOwner(target.getId());
        state.targetDwellBlocker = (dwellOwner != null && !dwellOwner.equals(robotCode)) ? dwellOwner : null;
        if (state.targetDwellBlocker != null) {
            waitIntents.clear(robotCode, kernelTaskId);
            return null;
        }
        int window = Math.min(windowProperties.getWindowSegments(), segmentIds.size());
        List<String> windowSegments = segmentIds.subList(0, window);
        List<String> windowWaypoints = route.waypointIds()
                .subList(0, Math.min(window + 1, route.waypointIds().size()));
        // openTCS 语义：目标点不提前锁，随最后一段的扩租进入租约（临近锁）。
        // 提前锁是 full-route 思维的残留——rolling 下目标被抢损失只有最后 K 段，
        // 而提前锁让 30 车高并发下场外车随机撞上被锁目标空等 300s（实测 42/100）。
        Set<String> windowHolds = new java.util.HashSet<>(windowWaypoints);
        // claim 提前注册：等待中的路线意图对其他机器人的对向检测可见（acquire 成功后 :537 幂等覆盖）
        routeRegistry.register(robotCode, kernelTaskId, resolveFloorId(state, state.goal()),
                route.waypointIds(), graph);
        String opposing = routeRegistry.findOpposingRobot(robotCode, windowWaypoints);
        if (opposing != null) {
            waitIntents.record(robotCode, kernelTaskId, windowSegments, windowHolds);
            return null;
        }
        int admission = trafficRegistry.tryAcquireWithCapacity(robotCode, windowSegments, windowHolds,
                Duration.ofMinutes(30), capacity);
        if (admission == TrafficRegistry.ACQUIRED) {
            waitIntents.clear(robotCode, kernelTaskId);
            return NavigationLease.ofRoute(route.waypointIds(), route.segments());
        }
        if (admission == TrafficRegistry.CONFLICT) {
            waitIntents.record(robotCode, kernelTaskId, windowSegments, windowHolds);
        }
        // GATED：在等路网容量而非具体资源——不登记 waitIntents（不构成等待环），
        // 排队可见性由 acquireTraffic 的"路网饱和等待中"事件承担
        return null;
    }

    private java.util.Optional<NavigationGraph> boundGraph(KernelTaskState state) {
        return state.mapBinding.snapshot().map(MapSnapshot::graph);
    }

    private WaypointMetadata resolveWaypoint(KernelTaskState state, TaskGoal goal) {
        var graph = boundGraph(state).orElse(null);
        if (graph == null) {
            return null;
        }
        String floorId = resolveFloorId(state, goal);
        return graph.waypointByIdOrName(floorId, goal.goalWaypointId()).orElse(null);
    }

    private String resolveFloorId(KernelTaskState state, TaskGoal goal) {
        if (goal != null && goal.floorId() != null && !goal.floorId().isBlank()) {
            return goal.floorId();
        }
        return state.mapBinding.snapshot().map(MapSnapshot::defaultFloorId).orElse(null);
    }

    private Map<String, Object> buildDescription(String kernelTaskId, TaskGoal goal, String navTargetPoint) {
        return buildDescription(kernelTaskId, goal, navTargetPoint, true);
    }

    /**
     * @param includeTemplateType 是否携带 task_template_type 标记：充电任务的导航段一律不带——
     *                            本体对充电模板任务会自充且行为不稳定（收到即充/到点才充，均不校验
     *                            是否在充电位上）；充电统一"纯导航到位 + start-activity 显式充电"
     */
    private Map<String, Object> buildDescription(String kernelTaskId, TaskGoal goal, String navTargetPoint,
                                                 boolean includeTemplateType) {
        Map<String, Object> description = new HashMap<>(goal.parameters() == null
                ? Map.of() : goal.parameters());
        description.put("rmf_task_id", kernelTaskId);
        // 新版架构：移动命令剥离模板 code（真机对 description.task_template_code 强校验，
        // 模板未下发会拒绝 navigate）；模板上下文由上层 start-activity 自带，与移动无关
        description.remove("task_template_code");
        if (includeTemplateType) {
            description.put("task_template_type", goal.category());
        }
        // RMS 契约：navigate 校验 description.nav_target_point（分段时为当前段目标点位名）
        if (navTargetPoint != null) {
            description.put("nav_target_point", navTargetPoint);
        } else if (goal.requiresNavigation()) {
            description.put("nav_target_point", goal.goalWaypointId());
        }
        return description;
    }

    long actionTimeoutSeconds(TaskGoal goal) {
        Object configured = goal.parameters() == null ? null : goal.parameters().get("action_timeout_seconds");
        if (configured instanceof Number number) {
            return number.longValue();
        }
        // 充电动作默认放宽到 1h（充满回执慢，生产任务流不带超时参数，300s 必超时）
        if (TaskCategories.CHARGE.equals(goal.category())) {
            return 3600;
        }
        return actionTimeoutDefaultSeconds;
    }

    /**
     * 回执后核验实际位置，旧帧及无效帧不通过；超时则返回偏差，由调用方失败并保留占用。
     */
    private double confirmArrivalDeviation(String robotCode, WaypointMetadata waypoint,
                                           String kernelTaskId, String waypointId,
                                           long commandIssuedAt, KernelTaskState state) {
        return confirmArrivalDeviation(robotCode, waypoint, kernelTaskId, waypointId,
                commandIssuedAt, state, ARRIVAL_TOLERANCE_METERS);
    }

    private double confirmArrivalDeviation(String robotCode, WaypointMetadata waypoint,
                                           String kernelTaskId, String waypointId,
                                           long commandIssuedAt, KernelTaskState state, double tolerance) {
        double deviation = Double.MAX_VALUE;
        int attempts = Math.max(1, arrivalConfirmAttempts);
        for (int attempt = 1; attempt <= attempts; attempt++) {
            if (attempt > 1) {
                try {
                    Thread.sleep(Math.max(0, arrivalConfirmIntervalMillis));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (state.isCanceled()) return Double.POSITIVE_INFINITY;
            deviation = arrivalDeviation(robotCode, waypoint, commandIssuedAt);
            if (withinTolerance(deviation, tolerance)) {
                if (attempt > 1) {
                    log.info("到达位置复核通过: task={} robot={} waypoint={} 首次偏差超阈，第 {} 次采样 {}m（状态帧滞后回执）",
                            kernelTaskId, robotCode, waypointId, attempt, String.format("%.1f", deviation));
                }
                return deviation;
            }
        }
        return deviation;
    }

    /** 仅消除坐标减法的浮点舍入误差（纳米级），不放宽业务精度。 */
    private boolean withinTolerance(double deviation, double tolerance) {
        return Double.isFinite(deviation) && deviation <= tolerance + 1e-9;
    }

    @SuppressWarnings("unused")
    private boolean withinArrivalTolerance(double deviation) {
        return withinTolerance(deviation, ARRIVAL_TOLERANCE_METERS);
    }

    /** 只能用本次指令下发后接收到的在线有效位置确认到点；缺失位置不得默认为原点。 */
    private double arrivalDeviation(String robotCode, WaypointMetadata waypoint, long commandIssuedAt) {
        RobotSnapshot snapshot = fleetStateMirror.list().stream()
                .filter(robot -> robotCode.equals(robot.getRobotCode())).findFirst().orElse(null);
        if (!validArrivalSnapshot(snapshot, commandIssuedAt)) return Double.POSITIVE_INFINITY;
        return Math.hypot(snapshot.getX() - waypoint.getX(), snapshot.getY() - waypoint.getY());
    }

    private boolean validArrivalSnapshot(RobotSnapshot snapshot, long commandIssuedAt) {
        if (snapshot == null) return false;
        long age = System.currentTimeMillis() - snapshot.getUpdatedAtMillis();
        return snapshot.isOnline() && snapshot.isPositionValid() && !Boolean.TRUE.equals(snapshot.getRmsOffline())
                && snapshot.getUpdatedAtMillis() >= commandIssuedAt
                && age >= 0 && age <= ARRIVAL_MAX_STATE_AGE_MILLIS
                && Double.isFinite(snapshot.getX()) && Double.isFinite(snapshot.getY());
    }

    private double latestRobotX(String robotCode) {
        return fleetStateMirror.list().stream()
                .filter(robot -> robotCode.equals(robot.getRobotCode()))
                .findFirst().map(RobotSnapshot::getX).orElse(0.0);
    }

    private double latestRobotY(String robotCode) {
        return fleetStateMirror.list().stream()
                .filter(robot -> robotCode.equals(robot.getRobotCode()))
                .findFirst().map(RobotSnapshot::getY).orElse(0.0);
    }

    /** 最新事件会覆盖明细，分配评分与规划路线必须随进度一起携带。 */
    private Map<String, Object> withAssignmentTrace(KernelTaskState state, Map<String, Object> detail) {
        List<Map<String, Object>> trace = state == null ? null : state.assignmentTrace();
        Map<String, Object> merged = new HashMap<>(detail == null ? Map.of() : detail);
        if (trace != null) merged.put("assignment_trace", trace);
        if (state != null && state.routeWaypointIds() != null && !state.routeWaypointIds().isEmpty()) {
            merged.put("route_waypoints", state.routeWaypointIds());
        }
        return merged;
    }

    /** 终态事件明细：分配评分 + 规划路线审计（detail.route_waypoints，随任务状态落库）。 */
    private Map<String, Object> terminalDetail(KernelTaskState state, Map<String, Object> detail) {
        Map<String, Object> merged = new HashMap<>(withAssignmentTrace(state, detail));
        if (state != null) {
            if (trafficRegistry.isAwaitingStop(state.robotCode())) merged.put("traffic_retained", true);
            state.mapBinding.snapshot().ifPresent(snapshot -> merged.put("map_binding", Map.of(
                    "map_name", snapshot.mapName(), "version", snapshot.version(),
                    "generation", snapshot.generation())));
        }
        List<String> route = state == null ? null : state.routeWaypointIds();
        if (route != null && !route.isEmpty()) {
            merged.put("route_waypoints", route);
        }
        return merged;
    }

    private void publishState(String kernelTaskId, String status, TaskRecord record, String robotCode,
                               TaskGoal goal, Map<String, Object> cancellation) {
        publishRaw(kernelTaskId, record, robotCode, goal, status, cancellation, null);
    }

    private void publishTerminal(String kernelTaskId, KernelTaskState state, String status, String message) {
        publishTerminal(kernelTaskId, state, status, message, Map.of());
    }

    private void publishTerminal(String kernelTaskId, KernelTaskState state, String status, String message,
                                   Map<String, Object> extraDetail) {
        retireTask(kernelTaskId);
        // 终态已定即收口任务登记：执行线程可能仍阻塞在命令 await（回执超时余量可达数十秒），
        // 而上层压测在失败终态出现后立即释放并重新 assign——若等 execute finally 再收口，
        // 新 assign 会撞"robot has unfinished scheduler tasks" 409（rolling 压测实测 19 次/100 轮）。
        // execute finally 的 finishTask 幂等（task 已移除则 no-op），双收口无害。
        try {
            assignmentRegistry.finishTask(kernelTaskId);
        } catch (RuntimeException failure) {
            // 登记收口写盘失败时保持既有行为：retainAndStop 由 execute finally 兜底
            log.warn("终态即时收口登记失败，交由执行收尾兜底: task_id={}", kernelTaskId, failure);
        }
        routeRegistry.clear(state.robotCode());
        publishRaw(kernelTaskId, null, state.robotCode(), state.goal(), status, null, message,
                terminalDetail(state, extraDetail));
        log.info("任务终态: task={} status={} message={}", kernelTaskId, status, message);
    }

    private void publishRaw(String kernelTaskId, TaskRecord record, String robotCode, TaskGoal goal,
                            String status, Map<String, Object> cancellation, String message) {
        publishRaw(kernelTaskId, record, robotCode, goal, status, cancellation, message, Map.of());
    }

    private void publishRaw(String kernelTaskId, TaskRecord record, String robotCode, TaskGoal goal,
                            String status, Map<String, Object> cancellation, String message,
                            Map<String, Object> extraDetail) {
        var fleet = fleetStateMirror.list().stream()
                .filter(robot -> robotCode != null && robotCode.equals(robot.getRobotCode()))
                .findFirst().map(RobotSnapshot::getFleetName).orElse(null);
        Map<String, Object> detail = new HashMap<>(goal == null ? Map.of() : goal.parameters());
        if (extraDetail != null && !extraDetail.isEmpty()) {
            detail.putAll(extraDetail);
        }
        TaskStateEvent event = TaskStateEvent.withMessage(kernelTaskId, status,
                goal == null ? null : goal.category(), detail, cancellation, fleet, robotCode,
                record == null ? null : record.getSchedulerRequestId(), message,
                System.currentTimeMillis());
        eventBus.publishTaskState(event);
    }

    /**
     * 停靠导航：质检动作完成后让出作业点，导航至停靠等待点（parameters.end_point）。
     *
     * @return 成功到达返回停靠点 id；失败返回 null（不阻断任务完成）
     */
    private String navigateToStandby(String kernelTaskId, KernelTaskState state, String robotCode,
                                     TaskGoal goal) {
        try {
            WaypointMetadata standbyTarget = resolveWaypoint(state,
                    new TaskGoal(goal.category(), goal.floorId(), goal.standbyWaypointId(),
                            null, null, null, goal.parameters()));
            if (standbyTarget == null) {
                log.warn("停靠点不存在，跳过停靠: task={} standby={}", kernelTaskId, goal.standbyWaypointId());
                return null;
            }
            NavigationLease lease = acquireTraffic(kernelTaskId, state, robotCode, standbyTarget);
            if (lease == null) {
                log.warn("停靠点交通占用超时，原地待命: task={} standby={}", kernelTaskId,
                        goal.standbyWaypointId());
                return null;
            }
            // 停靠段路线覆盖主路线（可视化跟随最后一段导航）
            routeRegistry.register(robotCode, kernelTaskId, resolveFloorId(state, goal),
                        lease.routeWaypointIds(), boundGraph(state).orElse(null));
            boolean standbyArrived = false;
            try {
                standbyArrived = navigateBySegments(kernelTaskId, state, robotCode, goal, lease, standbyTarget);
                return standbyArrived ? standbyTarget.getId() : null;
            } finally {
                // 同主流程：到达停靠点即原子登记驻留（停靠是最密集的并发场景——
                // 多任务同秒选同一停靠点，幽灵窗口下必然叠车）
                if (standbyArrived) {
                    trafficRegistry.releaseAllAndDwell(robotCode, standbyTarget.getId());
                } else {
                    if (state.navigationInFlight) retainAndStop(robotCode, "停靠导航未确认完成");
                    trafficRegistry.releaseAll(robotCode);
                }
                routeRegistry.clear(robotCode);
            }
        } catch (Exception e) {
            log.warn("停靠导航异常，原地待命: task={} error={}", kernelTaskId, e.getMessage());
            return null;
        }
    }

    private String safeDetail(String detail) {
        return detail == null || detail.isBlank() ? "未知原因" : detail;
    }

    private String generateKernelTaskId(TaskRecord record) {
        String category = record.getCategory() == null ? "task" : record.getCategory();
        return category + "." + Long.toString(Math.abs(UUID.randomUUID().getMostSignificantBits()), 36);
    }

    /** 导航占用信息：携带规划路径（途经点+段信息）供分段执行。 */
    private record NavigationLease(List<String> routeWaypointIds,
                                   List<com.zioneer.robotscheduler.core.routing.NavigationRoute.Segment> segments) {

        static NavigationLease single(String targetWaypointId) {
            return new NavigationLease(List.of(targetWaypointId), List.of());
        }

        static NavigationLease ofRoute(List<String> waypointIds,
                                       List<com.zioneer.robotscheduler.core.routing.NavigationRoute.Segment> segments) {
            return new NavigationLease(waypointIds, segments);
        }
    }

    /** 段 id 映射辅助。 */
    private static final class NavigationRouteSegmentIdMapper {

        private static String id(com.zioneer.robotscheduler.core.routing.NavigationRoute.Segment segment) {
            return segment.id();
        }
    }

    /** 内核任务执行状态。 */
    private static final class KernelTaskState {

        private final String schedulerRequestId;
        private final MapManager.MapBinding mapBinding;
        private boolean executionActive;
        private boolean retired;
        private volatile TaskGoal goal;
        private volatile String robotCode;
        private volatile ExecutionPhase phase = ExecutionPhase.QUEUED;
        private volatile boolean canceled;
        /** 发出导航后直到确认到达前，异常退出不能释放道路预约。 */
        private volatile boolean navigationInFlight;
        /** 静态图无路时直接报告配置/拓扑问题，不伪装成占用超时。 */
        private volatile boolean staticRouteUnreachable;
        /** 目标点被其他机器人驻留占用（目标不可改，等待无收益）：快速失败点名驻留者。 */
        private volatile String targetDwellBlocker;
        /** 自动分配评分明细（wire JSON 列表，underway 事件携带；指定机器人时为 null）。 */
        private volatile List<Map<String, Object>> assignmentTrace;
        /** 规划路线途经点（租约获取时登记；终态事件审计携带）。 */
        private volatile List<String> routeWaypointIds;

        private KernelTaskState(String schedulerRequestId, String robotCode, TaskGoal goal,
                                ExecutionPhase phase, MapManager.MapBinding mapBinding) {
            this.schedulerRequestId = schedulerRequestId;
            this.mapBinding = mapBinding;
            this.robotCode = robotCode;
            this.goal = goal;
            this.phase = phase;
        }

        synchronized boolean beginExecution() {
            if (executionActive || retired || canceled) {
                return false;
            }
            executionActive = true;
            return true;
        }

        synchronized void retire() {
            retired = true;
            if (!executionActive) {
                mapBinding.close();
            }
        }

        synchronized void finishExecution() {
            executionActive = false;
            mapBinding.close();
        }

        String schedulerRequestId() {
            return schedulerRequestId;
        }

        String robotCode() {
            return robotCode;
        }

        void assignRobot(String robot) {
            this.robotCode = robot;
        }

        TaskGoal goal() {
            return goal;
        }

        /** 目标更新（充电位被占自动改派场景）。 */
        void setGoal(TaskGoal goal) {
            this.goal = goal;
        }

        ExecutionPhase phase() {
            return phase;
        }

        List<Map<String, Object>> assignmentTrace() {
            return assignmentTrace;
        }

        void setAssignmentTrace(List<Map<String, Object>> trace) {
            this.assignmentTrace = trace;
        }

        List<String> routeWaypointIds() {
            return routeWaypointIds;
        }

        void setRouteWaypointIds(List<String> routeWaypointIds) {
            this.routeWaypointIds = routeWaypointIds;
        }

        boolean isCanceled() {
            return canceled;
        }

        void markCanceled() {
            this.canceled = true;
        }

        /** 原子排队取消：仅当仍处 QUEUED 且未取消时生效（与 markRunning 互斥决定取消分支）。 */
        synchronized boolean cancelFromQueue() {
            if (phase != ExecutionPhase.QUEUED || canceled) {
                return false;
            }
            canceled = true;
            return true;
        }

        /** 相位只进不退：仅 QUEUED→RUNNING 生效（取消后的任务不会被迟到的执行线程拉回运行）。 */
        synchronized void markRunning() {
            if (phase == ExecutionPhase.QUEUED) {
                phase = ExecutionPhase.RUNNING;
            }
        }
    }

    /** 等待自动分配的任务。 */
    private record PendingAssignment(String kernelTaskId, TaskRecord record, TaskGoal goal,
                                     String fleetName, String robotGroup, long deadlineMillis) {
    }

    private enum ExecutionPhase {
        QUEUED, RUNNING, DONE
    }
}
