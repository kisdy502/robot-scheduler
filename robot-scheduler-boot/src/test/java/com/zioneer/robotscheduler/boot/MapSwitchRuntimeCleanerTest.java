package com.zioneer.robotscheduler.boot;

import com.zioneer.robotscheduler.core.map.MapActivationConflictException;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.map.MapMetadataParser;
import com.zioneer.robotscheduler.core.repository.MapArchiveRepository;
import com.zioneer.robotscheduler.core.task.TaskExecutionEngine;
import com.zioneer.robotscheduler.core.traffic.ActiveRouteRegistry;
import com.zioneer.robotscheduler.core.traffic.InMemoryTrafficRegistry;
import com.zioneer.robotscheduler.core.traffic.WaitIntentRegistry;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MapSwitchRuntimeCleanerTest {
    // 门禁收敛（2026-12-19）：外部作业不阻塞切图——外业机器人不导航、原地驻留，
    // 与空闲驻留等价；作业回执与 taskflow 上下文不依赖调度地图。
    @Test
    void externalOperation_doesNotBlockMapSwitch() {
        var maps = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        var traffic = new InMemoryTrafficRegistry();
        var engine = mock(TaskExecutionEngine.class);
        when(engine.cancelQueuedTasksForMapSwitch(anyString())).thenReturn(List.of());
        new MapSwitchRuntimeCleaner(maps, traffic, new WaitIntentRegistry(),
                new ActiveRouteRegistry(maps), engine).register();
        String json = """
                {"versionInfo":{"version":"v1","status":"published"},
                 "mapInfo":{"mapName":"External","floors":[{"floorId":"F1","defaultMaxSpeed":1.0,
                  "waypoints":[{"id":"A","type":"path","position":[0,0,0]}],"paths":[]}]}}
                """;
        maps.activateFromJson(json, null, null);
        var owners = new com.zioneer.robotscheduler.core.fleet.TaskAssignmentRegistry();
        owners.assign("flow", "R1");
        owners.startOperation("flow", "R1", "photo");
        maps.activateFromJson(json.replace("v1", "v2"), null, null);
        assertThat(maps.activeSnapshot().orElseThrow().version()).isEqualTo("v2");
        owners.finishOperation("flow", "R1", "photo");
    }

    @Test
    void wiredGuard_allowsSwitchWithIdleDwellAndClearsRuntime() {
        String json = """
                {"versionInfo":{"version":"v1","status":"published"},
                 "mapInfo":{"mapName":"Wiring","floors":[{"floorId":"F1","defaultMaxSpeed":1.0,
                  "waypoints":[{"id":"A","type":"path","position":[0,0,0]}],"paths":[]}]}}
                """;
        MapManager maps = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        InMemoryTrafficRegistry traffic = new InMemoryTrafficRegistry();
        WaitIntentRegistry waits = new WaitIntentRegistry();
        ActiveRouteRegistry routes = new ActiveRouteRegistry(maps);
        var engine = mock(TaskExecutionEngine.class);
        when(engine.cancelQueuedTasksForMapSwitch(anyString())).thenReturn(List.of());
        new MapSwitchRuntimeCleaner(maps, traffic, waits, routes, engine).register();
        maps.activateFromJson(json, null, null);
        traffic.updateDwell("R1", "A", null);
        waits.record("R2", List.of("P"));
        routes.register("R1", "task", "F1", List.of("A"));
        // 空闲驻留不再阻塞切图（旧图点位 ID 切图后自动失效，位置跟踪重新吸附）
        maps.activateFromJson(json.replace("v1", "v2"), null, null);
        assertThat(maps.activeSnapshot().orElseThrow().version()).isEqualTo("v2");
        assertThat(waits.snapshot()).isEmpty();
        assertThat(routes.snapshot()).isEmpty();
        assertThat(traffic.occupiedWaypoints()).isEmpty();
    }

    @Test
    void wiredGuard_rejectsTaskOccupationAndPreservesRuntime() {
        String json = """
                {"versionInfo":{"version":"v1","status":"published"},
                 "mapInfo":{"mapName":"Wiring","floors":[{"floorId":"F1","defaultMaxSpeed":1.0,
                  "waypoints":[{"id":"A","type":"path","position":[0,0,0]}],"paths":[]}]}}
                """;
        MapManager maps = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        InMemoryTrafficRegistry traffic = new InMemoryTrafficRegistry();
        WaitIntentRegistry waits = new WaitIntentRegistry();
        ActiveRouteRegistry routes = new ActiveRouteRegistry(maps);
        var engine = mock(TaskExecutionEngine.class);
        when(engine.cancelQueuedTasksForMapSwitch(anyString())).thenReturn(List.of());
        new MapSwitchRuntimeCleaner(maps, traffic, waits, routes, engine).register();
        maps.activateFromJson(json, null, null);
        // 任务路线预约（而非驻留）仍阻塞切图；拒绝时不动运行态
        traffic.tryAcquire("R1", List.of("PATH_1#2-3"), java.util.Set.of("A"), java.time.Duration.ofMinutes(1));
        assertThatThrownBy(() -> maps.activateFromJson(json.replace("v1", "v2"), null, null))
                .isInstanceOf(MapActivationConflictException.class);
        assertThat(traffic.occupiedWaypoints()).contains("A");
        traffic.releaseAll("R1");
        maps.activateFromJson(json.replace("v1", "v2"), null, null);
        assertThat(maps.activeSnapshot().orElseThrow().version()).isEqualTo("v2");
    }

    // 门禁收敛：排队任务在激活门禁通过后批量取消（取消原因携带目标地图），然后激活成功
    @Test
    void wiredDiscarder_cancelsQueuedTasksOnSwitch() {
        String json = """
                {"versionInfo":{"version":"v1","status":"published"},
                 "mapInfo":{"mapName":"Wiring","floors":[{"floorId":"F1","defaultMaxSpeed":1.0,
                  "waypoints":[{"id":"A","type":"path","position":[0,0,0]}],"paths":[]}]}}
                """;
        MapManager maps = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        var engine = mock(TaskExecutionEngine.class);
        when(engine.cancelQueuedTasksForMapSwitch(anyString())).thenReturn(List.of());
        when(engine.cancelQueuedTasksForMapSwitch("地图已切换到 Wiring v2，旧地图排队任务取消"))
                .thenReturn(List.of("task-1", "task-2"));
        new MapSwitchRuntimeCleaner(maps, new InMemoryTrafficRegistry(), new WaitIntentRegistry(),
                new ActiveRouteRegistry(maps), engine).register();
        maps.activateFromJson(json, null, null);
        maps.activateFromJson(json.replace("v1", "v2"), null, null);
        assertThat(maps.activeSnapshot().orElseThrow().version()).isEqualTo("v2");
        org.mockito.Mockito.verify(engine).cancelQueuedTasksForMapSwitch(
                "地图已切换到 Wiring v2，旧地图排队任务取消");
    }

    // 场景：切图后重启（存档激活 v2，恢复占用还写着 v1 的旧图驻留）
    // 预期：自愈——丢弃旧图占用并正常启动，不再拒绝
    @Test
    void staleRecoveryAfterSwitch_discardsOccupationsInsteadOfRefusingStartup() {
        String json = """
                {"versionInfo":{"version":"v1","status":"published"},
                 "mapInfo":{"mapName":"Wiring","floors":[{"floorId":"F1","defaultMaxSpeed":1.0,
                  "waypoints":[{"id":"A","type":"path","position":[0,0,0]}],"paths":[]}]}}
                """;
        var archiveRepository = mock(MapArchiveRepository.class);
        MapManager maps = new MapManager(new MapMetadataParser(), archiveRepository);
        InMemoryTrafficRegistry traffic = new InMemoryTrafficRegistry();
        new MapSwitchRuntimeCleaner(maps, traffic, new WaitIntentRegistry(),
                new ActiveRouteRegistry(maps), mock(TaskExecutionEngine.class)).register();
        traffic.updateDwell("R1", "A", null);
        // 模拟重启：恢复占用引用旧图 v1，存档激活的已是切图后的 v2
        maps.requireRecoveryMap("Wiring", "v1");
        var archive = new com.zioneer.robotscheduler.core.repository.MapArchive();
        archive.setMetadataJson(json.replace("v1", "v2"));
        org.mockito.Mockito.when(archiveRepository.findActive())
                .thenReturn(java.util.Optional.of(archive));

        assertThat(maps.loadFromArchive()).isTrue();
        assertThat(maps.activeSnapshot().orElseThrow().version()).isEqualTo("v2");
        assertThat(traffic.occupiedWaypoints()).isEmpty();
    }
}
