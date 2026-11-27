package com.zioneer.robotscheduler.boot;

import com.zioneer.robotscheduler.core.fleet.TaskAssignmentRegistry;
import com.zioneer.robotscheduler.core.map.MapActivationConflictException;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.map.MapMetadataParser;
import com.zioneer.robotscheduler.core.repository.MapArchiveRepository;
import com.zioneer.robotscheduler.core.traffic.ActiveRouteRegistry;
import com.zioneer.robotscheduler.core.traffic.InMemoryTrafficRegistry;
import com.zioneer.robotscheduler.core.traffic.WaitIntentRegistry;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class MapSwitchRuntimeCleanerTest {
    // 驻留位置帧尚未到达时，外部作业也应阻止切图；作业结束后允许激活新版本。
    @Test
    void externalOperationBlocksMapSwitchEvenBeforeDwellFrameArrives() {
        var maps = new MapManager(new MapMetadataParser(), mock(MapArchiveRepository.class));
        var traffic = new InMemoryTrafficRegistry();
        var owners = new TaskAssignmentRegistry();
        new MapSwitchRuntimeCleaner(owners, maps, traffic, new WaitIntentRegistry(),
                new ActiveRouteRegistry(maps)).register();
        String json = """
                {"versionInfo":{"version":"v1","status":"published"},
                 "mapInfo":{"mapName":"External","floors":[{"floorId":"F1","defaultMaxSpeed":1.0,
                  "waypoints":[{"id":"A","type":"path","position":[0,0,0]}],"paths":[]}]}}
                """;
        maps.activateFromJson(json, null, null);
        owners.assign("flow", "R1");
        owners.startOperation("flow", "R1", "photo");
        assertThatThrownBy(() -> maps.activateFromJson(json.replace("v1", "v2"), null, null))
                .isInstanceOf(MapActivationConflictException.class);
        owners.finishOperation("flow", "R1", "photo");
        maps.activateFromJson(json.replace("v1", "v2"), null, null);
        assertThat(maps.activeSnapshot().orElseThrow().version()).isEqualTo("v2");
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
        new MapSwitchRuntimeCleaner(new TaskAssignmentRegistry(), maps, traffic, waits, routes).register();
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
        new MapSwitchRuntimeCleaner(new TaskAssignmentRegistry(), maps, traffic, waits, routes).register();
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
        new MapSwitchRuntimeCleaner(new TaskAssignmentRegistry(), maps, traffic,
                new WaitIntentRegistry(), new ActiveRouteRegistry(maps)).register();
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
