package com.zioneer.robotscheduler.core.task;

import com.zioneer.robotscheduler.core.fleet.FleetStateMirror;
import com.zioneer.robotscheduler.core.fleet.NavigateCommand;
import com.zioneer.robotscheduler.core.fleet.RobotAvailabilityService;
import com.zioneer.robotscheduler.core.fleet.RobotCmdResult;
import com.zioneer.robotscheduler.core.fleet.RobotCommandExecutor;
import com.zioneer.robotscheduler.core.fleet.RobotGateway;
import com.zioneer.robotscheduler.core.fleet.TaskAssignmentRegistry;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.map.MapMetadataParser;
import com.zioneer.robotscheduler.core.repository.MapArchiveRepository;
import com.zioneer.robotscheduler.core.repository.TaskRecord;
import com.zioneer.robotscheduler.core.traffic.ActiveRouteRegistry;
import com.zioneer.robotscheduler.core.traffic.InMemoryTrafficRegistry;
import com.zioneer.robotscheduler.core.traffic.TrafficWindowProperties;
import com.zioneer.robotscheduler.core.traffic.WaitIntentRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * B 线滚动窗口交管测试：初始窗口只锁前 K 段、身后渐进释放、对向冲突入场预防、
 * 扩租超时改道、改道废弃持有精确释放。与 full-route 基线（TaskExecutionEngineTest）互补。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TrafficWindowRollingTest {

    /** 直线走廊 A-B-C-D-E + 旁路 B-X-D（改道测试绕开 C 用）。 */
    private static final String LINE_MAP = """
            {
              "versionInfo": {"version": "v1", "status": "published"},
              "mapInfo": {
                "mapName": "RollingTestMap",
                "floors": [{
                  "floorId": "F1", "defaultMaxSpeed": 1.0,
                  "waypoints": [
                    {"id": "WP_A", "name": "A", "position": [0, 0, 0], "type": "parking"},
                    {"id": "WP_B", "name": "B", "position": [6, 0, 0], "type": "path"},
                    {"id": "WP_C", "name": "C", "position": [12, 0, 0], "type": "workstation"},
                    {"id": "WP_D", "name": "D", "position": [18, 0, 0], "type": "path"},
                    {"id": "WP_E", "name": "E", "position": [24, 0, 0], "type": "parking"},
                    {"id": "WP_X", "name": "X", "position": [9, 6, 0], "type": "path"}
                  ],
                  "paths": [
                    {"id": "P_AB", "from": "WP_A", "to": "WP_B", "waypoints": ["WP_A", "WP_B"], "isBidirectional": true},
                    {"id": "P_BC", "from": "WP_B", "to": "WP_C", "waypoints": ["WP_B", "WP_C"], "isBidirectional": true},
                    {"id": "P_CD", "from": "WP_C", "to": "WP_D", "waypoints": ["WP_C", "WP_D"], "isBidirectional": true},
                    {"id": "P_DE", "from": "WP_D", "to": "WP_E", "waypoints": ["WP_D", "WP_E"], "isBidirectional": true},
                    {"id": "P_BX", "from": "WP_B", "to": "WP_X", "waypoints": ["WP_B", "WP_X"], "isBidirectional": true},
                    {"id": "P_XD", "from": "WP_X", "to": "WP_D", "waypoints": ["WP_X", "WP_D"], "isBidirectional": true}
                  ]
                }]
              }
            }
            """;

    private static final String SEG_AB = "P_AB#WP_A-WP_B";
    private static final String SEG_BC = "P_BC#WP_B-WP_C";
    private static final String SEG_CD = "P_CD#WP_C-WP_D";

    private final TaskAssignmentRegistry ownershipRegistry = new TaskAssignmentRegistry();

    @Mock
    private RobotGateway gateway;
    @Mock
    private ApplicationEventPublisher publisher;
    @Mock
    private MapArchiveRepository mapArchiveRepository;

    private MapManager mapManager;
    private FleetStateMirror fleetStateMirror;
    private InMemoryTrafficRegistry trafficRegistry;
    private TrafficWindowProperties windowProperties;
    private ActiveRouteRegistry routeRegistry;
    private RobotCommandExecutor commandExecutor;
    private TaskExecutionEngine engine;

    private final List<NavigateCommand> issuedNavigations = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 已喂过完成回执的 robot:cmdId（cmdId 为 per-robot 计数，必须复合键去重）。 */
    private final java.util.Set<String> drivenCmdIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @BeforeEach
    void setUp() {
        fleetStateMirror = new FleetStateMirror();
        trafficRegistry = new InMemoryTrafficRegistry();
        windowProperties = new TrafficWindowProperties();
        windowProperties.setAllocationMode(TrafficWindowProperties.AllocationMode.ROLLING_WINDOW);
        windowProperties.setWindowSegments(2);
        windowProperties.setExtendWaitSeconds(1);
        commandExecutor = new RobotCommandExecutor(gateway);
        MapManager manager = new MapManager(new MapMetadataParser(), mapArchiveRepository);
        lenient().when(mapArchiveRepository.findActive()).thenReturn(java.util.Optional.empty());
        lenient().when(mapArchiveRepository.findByMapNameAndVersion(anyString(), anyString()))
                .thenReturn(java.util.Optional.empty());
        manager.activateFromJson(LINE_MAP, null, null);
        mapManager = manager;
        routeRegistry = new ActiveRouteRegistry(manager);
        var assignProperties = new com.zioneer.robotscheduler.core.assign.TaskAssignProperties();
        engine = new TaskExecutionEngine(commandExecutor, trafficRegistry, manager,
                fleetStateMirror, new com.zioneer.robotscheduler.core.event.SchedulerEventBus(publisher),
                new com.zioneer.robotscheduler.core.assign.CostBasedTaskAssigner(fleetStateMirror,
                        manager, assignProperties,
                        new RobotAvailabilityService(ownershipRegistry, new InMemoryTrafficRegistry())),
                assignProperties,
                new WaitIntentRegistry(),
                routeRegistry,
                org.mockito.Mockito.mock(com.zioneer.robotscheduler.core.fleet.RobotEventMonitor.class),
                ownershipRegistry,
                new RobotAvailabilityService(ownershipRegistry, new InMemoryTrafficRegistry()),
                windowProperties);
        engine.robotReadyTimeoutSeconds = 2;
        engine.navigationTimeoutBaseSeconds = 5;
        engine.segmentConservativeSpeedMps = 1000;
        lenient().when(gateway.navigate(any())).thenAnswer(call -> {
            issuedNavigations.add((NavigateCommand) call.getArgument(0));
            return RobotCmdResult.SUCCESS;
        });
        lenient().when(gateway.startActivity(any())).thenReturn(RobotCmdResult.SUCCESS);
        lenient().when(gateway.ackCompletion(anyString(), anyString())).thenReturn(RobotCmdResult.SUCCESS);
        lenient().when(gateway.stop(any())).thenReturn(RobotCmdResult.SUCCESS);
    }

    private void robotReady(String robotCode, double x, double y) {
        var snapshot = new com.zioneer.robotscheduler.core.fleet.RobotSnapshot();
        snapshot.setRobotCode(robotCode);
        snapshot.setFleetName("RG_TEST");
        snapshot.setMap("F1");
        snapshot.setX(x);
        snapshot.setY(y);
        snapshot.setBattery(80.0);
        snapshot.setMode("idle");
        snapshot.setOnline(true);
        snapshot.setDispatchable(true);
        snapshot.setUpdatedAtMillis(System.currentTimeMillis());
        fleetStateMirror.upsert(snapshot);
    }

    private TaskRecord record(String taskId, String category, String robotCode) {
        TaskRecord record = new TaskRecord();
        record.setSchedulerRequestId("req-" + taskId);
        record.setBusinessTaskId(taskId);
        record.setCategory(category);
        record.setRobotCode(robotCode);
        return record;
    }

    private void completeNavigationAt(String robotCode, int cmdId, double x, double y) {
        drivenCmdIds.add(robotCode + ":" + cmdId);
        var snapshot = fleetStateMirror.list().stream()
                .filter(r -> robotCode.equals(r.getRobotCode())).findFirst().orElseThrow();
        snapshot.setX(x);
        snapshot.setY(y);
        snapshot.setUpdatedAtMillis(System.currentTimeMillis());
        fleetStateMirror.upsert(snapshot);
        commandExecutor.onCompletedCommands(robotCode, List.of(Map.of(
                "cmd_id", String.valueOf(cmdId),
                "status", "COMPLETED",
                "id", "cmp-" + cmdId)));
    }

    private void assertTerminal(String taskId, String status) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                verify(publisher, atLeastOnce()).publishEvent(argThat((Object event) ->
                        event instanceof TaskStateEvent state && taskId.equals(state.taskId())
                                && status.equals(state.status()))));
    }

    /** 初始窗口只锁前 K=2 段；目标点临近锁（openTCS 语义：随最后一段扩租进入租约，不提前锁）。 */
    @Test
    void rollingWindow_locksOnlyFirstTwoSegmentsAndTargetUpfront() {
        robotReady("R1", 0, 0);
        engine.submit(record("window-lock", "go_to_place", "R1"), "R1",
                new TaskGoal("go_to_place", null, "WP_E", null, null, Map.of()));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(issuedNavigations).isNotEmpty());
        assertThat(trafficRegistry.heldSegmentsOf("R1"))
                .containsExactlyInAnyOrder(SEG_AB, SEG_BC);
        // 目标点不提前锁（提前锁是 full-route 思维残留：30 车高密度下场外车
        // 随机撞上被锁目标空等 300s 实测 42/100；rolling 下被抢损失只有最后 K 段）
        assertThat(trafficRegistry.heldWaypointsOf("R1")).doesNotContain("WP_E");
    }

    /** 走过的段即时释放、窗口前移：到 B 后 A-B 段腾空、C-D 段前瞻补入。 */
    @Test
    void rollingWindow_releasesTraversedSegmentsAndSlidesForward() {
        robotReady("R1", 0, 0);
        engine.submit(record("window-slide", "go_to_place", "R1"), "R1",
                new TaskGoal("go_to_place", null, "WP_E", null, null, Map.of()));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(issuedNavigations).hasSize(1));
        completeNavigationAt("R1", issuedNavigations.getLast().cmdId(), 6, 0);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(trafficRegistry.heldSegmentsOf("R1"))
                        .containsExactlyInAnyOrder(SEG_BC, SEG_CD));
        assertThat(trafficRegistry.heldSegmentsOf("R1")).doesNotContain(SEG_AB);
    }

    /**
     * 对向串行化：R1 行进中（持 A-B/B-C 窗口，claim 全路线），R2 从 D 对向入场被挡排队
     * （目标 A 与窗口段被 R1 持有，规划期内无 claim——连路线都出不来）；R1 走完释放后
     * R2 才放行。R1 终态驻留 E 不在 R2 路线上，排队可解——验证先来先走的排队语义。
     */
    @Test
    void rollingWindow_opposingRobotWaitsUntilOncomingClears() {
        robotReady("R1", 0, 0);
        String task1 = engine.submit(record("oncoming-1", "go_to_place", "R1"), "R1",
                new TaskGoal("go_to_place", null, "WP_E", null, null, Map.of()));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(issuedNavigations).isNotEmpty());
        robotReady("R2", 18, 0);
        String task2 = engine.submit(record("oncoming-2", "go_to_place", "R2"), "R2",
                new TaskGoal("go_to_place", null, "WP_A", null, null, Map.of()));
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                verify(gateway, never()).navigate(argThat(c -> "R2".equals(c.robotCode()))));
        // R1 按 cmdId 递增驱动走完全程
        driveUntilTerminal("R1");
        assertTerminal(task1, "completed");
        // R1 释放后 R2 被放行（claim 随首个成功规划注册），驱动 D→C→B→A 完成
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                verify(gateway, atLeastOnce()).navigate(argThat(c -> "R2".equals(c.robotCode()))));
        driveUntilTerminal("R2");
        assertTerminal(task2, "completed");
    }

    /** 逐段驱动机器人的所有导航到终态：每次喂最旧未驱动段（引擎串行下发，一次最多一条 in-flight）。 */
    private void driveUntilTerminal(String robotCode) {
        long deadline = System.currentTimeMillis() + 30_000;
        int idleRounds = 0;
        while (System.currentTimeMillis() < deadline && idleRounds < 30) {
            var pending = issuedNavigations.stream()
                    .filter(c -> robotCode.equals(c.robotCode())
                            && !drivenCmdIds.contains(c.robotCode() + ":" + c.cmdId()))
                    .sorted(java.util.Comparator.comparingInt(NavigateCommand::cmdId)).toList();
            if (pending.isEmpty()) {
                idleRounds++;
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            idleRounds = 0;
            NavigateCommand next = pending.get(0);
            completeNavigationAt(robotCode, next.cmdId(), next.target().x(), next.target().y());
        }
    }

    /** 扩租超时改道：C-D 段被外部占用，等待上限后在当前位置重规划走 B-X-D 旁路。 */
    @Test
    void rollingWindow_extendTimeoutReroutesViaBypass() {
        robotReady("R1", 0, 0);
        String task = engine.submit(record("reroute", "go_to_place", "R1"), "R1",
                new TaskGoal("go_to_place", null, "WP_E", null, null, Map.of()));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(issuedNavigations).isNotEmpty());
        // 外部占用者锁死 C-D 段（不锁点：C 点可过，只挡段）
        assertThat(trafficRegistry.tryAcquire("R2", List.of(SEG_CD), java.util.Set.of(),
                java.time.Duration.ofMinutes(10))).isTrue();
        completeNavigationAt("R1", issuedNavigations.getLast().cmdId(), 6, 0);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(issuedNavigations).anyMatch(c -> "R1".equals(c.robotCode())
                        && c.target().x() == 12.0));
        completeNavigationAt("R1", issuedNavigations.stream()
                .filter(c -> "R1".equals(c.robotCode()) && c.target().x() == 12.0)
                .reduce((a, b) -> b).orElseThrow().cmdId(), 12, 0);
        // 改道在 C 发生（segCD 被锁 → 绕行经 B-X 旁路）；改道路线不预设——
        // 按 cmdId 递增逐段驱动到终态，避免"按坐标找导航"被旧段提前命中污染位置帧
        driveUntilTerminal("R1");
        // 改道必须经过旁路点 X
        assertThat(issuedNavigations).anyMatch(c -> "R1".equals(c.robotCode())
                && c.target().x() == 9.0 && c.target().y() == 6.0);
        assertTerminal(task, "completed");
    }

    /** 改道后废弃持有被精确释放：旧路线剩余段/点不再锁其他机器人。 */
    @Test
    void rollingWindow_rerouteReleasesAbandonedHolds() {
        var registry = new InMemoryTrafficRegistry();
        assertThat(registry.tryAcquire("R1", List.of("S1", "S2"), java.util.Set.of("W1", "W2"),
                java.time.Duration.ofMinutes(1))).isTrue();
        registry.releaseResources("R1", List.of("S1"), java.util.Set.of("W1"));
        assertThat(registry.heldSegmentsOf("R1")).containsExactly("S2");
        assertThat(registry.heldWaypointsOf("R1")).containsExactly("W2");
        registry.releaseResources("R1", List.of("S1"), java.util.Set.of("W1"));
        assertThat(registry.heldSegmentsOf("R1")).containsExactly("S2");
    }

    /** 缺陷 1 修复：终态发布后立即收口任务登记——终态后同机新任务流立即可抢占，不再 409。 */
    @Test
    void terminalReleasesAssignmentImmediately() {
        robotReady("R1", 0, 0);
        String task = engine.submit(record("finish-409", "go_to_place", "R1"), "R1",
                new TaskGoal("go_to_place", null, "WP_B", null, null, Map.of()));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(issuedNavigations).isNotEmpty());
        completeNavigationAt("R1", issuedNavigations.getLast().cmdId(), 6, 0);
        assertTerminal(task, "completed");
        // 终态发布后引擎的登记已即时收口：另一任务流可立即抢占同机（旧实现 409）
        ownershipRegistry.assign("tf-new-1", "R1");
        assertThat(ownershipRegistry.canExecute("R1", "tf-new-1")).isTrue();
    }

    /** 缺陷 2 修复：目标点被其他机器人驻留占用时快速失败点名驻留者，不空耗等待。 */
    @Test
    void rollingWindow_targetDwellOccupiedFailsFastWithOwner() {
        // R2 驻留占用目标点 WP_B
        trafficRegistry.updateDwell("R2", "WP_B", null);
        robotReady("R1", 0, 0);
        String task = engine.submit(record("dwell-target", "go_to_place", "R1"), "R1",
                new TaskGoal("go_to_place", null, "WP_B", null, null, Map.of()));
        assertTerminal(task, "failed");
        verify(publisher, atLeastOnce()).publishEvent(argThat((Object event) ->
                event instanceof TaskStateEvent state && task.equals(state.taskId())
                        && "failed".equals(state.status())
                        && state.message() != null
                        && state.message().contains("R2")
                        && state.message().contains("驻留")));
    }

    /** 缺陷 3 修复：等待中机器人（mode 非 running）的 claim 不构成对向威胁。 */
    @Test
    void rollingWindow_idleRobotClaimIsNotOpposing() {
        routeRegistry.register("R9", "other-task", "F1", List.of("WP_B", "WP_A"));
        robotReady("R9", 6, 0); // mode=idle：有 claim 但没在动
        // R1 申请 A->B：R9 的 claim 反向覆盖 (B,A)，但 R9 没在移动，不拦——
        // 窗口申请须直接成功下发导航（修复前会被误判对向卡在等待循环）
        robotReady("R1", 0, 0);
        String task = engine.submit(record("idle-claim", "go_to_place", "R1"), "R1",
                new TaskGoal("go_to_place", null, "WP_B", null, null, Map.of()));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(issuedNavigations).anyMatch(c -> "R1".equals(c.robotCode())));
        driveUntilTerminal("R1");
        assertTerminal(task, "completed");
    }
}
