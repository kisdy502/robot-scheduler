package com.zioneer.robotscheduler.boot;

import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.task.TaskExecutionEngine;
import com.zioneer.robotscheduler.core.traffic.ActiveRouteRegistry;
import com.zioneer.robotscheduler.core.traffic.TrafficRegistry;
import com.zioneer.robotscheduler.core.traffic.WaitIntentRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 地图热切换运行态清理：门禁收敛为"只有移动中机器人挡切图"——路线预约/停止确认阻塞；
 * 静止驻留与外部作业不阻塞；排队/无租约任务在激活瞬间批量取消（机器人 0 损失）。
 * 激活时统一清理旧等待意图、路线与驻留（旧图资源 ID 在新图中无意义）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MapSwitchRuntimeCleaner {

    private final MapManager mapManager;
    private final TrafficRegistry trafficRegistry;
    private final WaitIntentRegistry waitIntentRegistry;
    private final ActiveRouteRegistry routeRegistry;
    private final TaskExecutionEngine executionEngine;

    @PostConstruct
    void register() {
        mapManager.setActivationBlockers(() ->
                java.util.List.copyOf(trafficRegistry.blockingOccupationRobots()));
        mapManager.setQueuedTaskDiscarder((mapName, version) ->
                executionEngine.cancelQueuedTasksForMapSwitch(
                        "地图已切换到 " + mapName + " " + version + "，旧地图排队任务取消"));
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
