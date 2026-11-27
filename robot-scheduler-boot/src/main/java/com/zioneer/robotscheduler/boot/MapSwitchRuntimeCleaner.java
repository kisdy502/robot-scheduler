package com.zioneer.robotscheduler.boot;

import com.zioneer.robotscheduler.core.fleet.TaskAssignmentRegistry;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.traffic.ActiveRouteRegistry;
import com.zioneer.robotscheduler.core.traffic.TrafficRegistry;
import com.zioneer.robotscheduler.core.traffic.WaitIntentRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 地图热切换运行态清理：任务占用（路线预约/停止确认/外部作业）时禁止切图；
 * 静止机器人驻留不算阻塞——激活时统一清理旧等待意图、路线与驻留
 * （旧图资源 ID 在新图中无意义，保留会导致规划误判阻塞、重启恢复卡死）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MapSwitchRuntimeCleaner {

    private final TaskAssignmentRegistry assignmentRegistry;
    private final MapManager mapManager;
    private final TrafficRegistry trafficRegistry;
    private final WaitIntentRegistry waitIntentRegistry;
    private final ActiveRouteRegistry routeRegistry;

    @PostConstruct
    void register() {
        mapManager.setActivationBlocked(() ->
                assignmentRegistry.hasExternalOperations() || trafficRegistry.hasBlockingOccupations());
        mapManager.setOnActivated(() -> {
            waitIntentRegistry.clearAll();
            routeRegistry.clearAll();
            trafficRegistry.clearAllForMapSwitch();
            log.info("地图切换前：已清理旧等待意图、活动路线与交通占用（含驻留）");
        });
        // 启动时恢复占用与存档地图版本不符：丢弃旧图占用并清库，而不是拒绝启动
        mapManager.setStaleRecoveryCleanup(trafficRegistry::clearAllForMapSwitch);
    }
}
