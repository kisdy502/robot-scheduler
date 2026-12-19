package com.zioneer.robotscheduler.boot;

import com.zioneer.robotscheduler.core.fleet.FleetStateMirror;
import com.zioneer.robotscheduler.core.traffic.TrafficRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 失联停止确认超时降级驱动：周期扫描挂起的 stopHolds，超时即降级
 * （释放冻结预约、保留驻留障碍、不再挡切图）。
 * 2026-12-01/02 四种触发实录的根治：失联/地图不一致/进程被杀/重启残留的
 * stopHolds 永远等不到静止帧确认，切图门禁被永久卡死只能修库。
 *
 * <p>失联感知加速（2026-12-14）：离线机器人不可能产生静止确认帧，
 * 适用更短的 offline 阈值——实录仿真机 VM 反复掉线，每次掉线挂起都重置
 * 10 分钟时钟，切图窗口反复被挡。在线挂起仍用完整阈值（慢确认/重发中）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StopHoldDegradeScheduler {

    private final TrafficRegistry trafficRegistry;
    private final FleetStateMirror fleetStateMirror;

    @Value("${robot.scheduler.map.stop-hold-degrade-millis:600000}")
    private long degradeTimeoutMillis;

    /** 离线机器人专用阈值（毫秒）：默认 120s，给"短暂失联后回来确认"留一点余量。 */
    @Value("${robot.scheduler.map.stop-hold-offline-degrade-millis:120000}")
    private long offlineDegradeMillis;

    @Scheduled(fixedDelay = 30_000)
    public void degradeStale() {
        try {
            List<String> degraded = trafficRegistry.degradeStaleStopHolds(
                    degradeTimeoutMillis, offlineDegradeMillis, this::isOffline);
            if (!degraded.isEmpty()) {
                log.warn("停止确认超时降级（释放冻结预约，保留驻留，切图不再阻塞）: robots={}", degraded);
            }
        } catch (RuntimeException e) {
            log.warn("停止确认降级扫描失败（下轮重试）: {}", e.getMessage());
        }
    }

    /** 离线判定：状态帧超时（15s TTL）；镜像中查无此机器人（重启后从未上线）视为离线。 */
    private boolean isOffline(String robotCode) {
        return fleetStateMirror.find(robotCode)
                .map(snapshot -> !fleetStateMirror.isOnline(snapshot))
                .orElse(true);
    }
}
