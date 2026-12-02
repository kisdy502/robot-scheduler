package com.zioneer.robotscheduler.boot;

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
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StopHoldDegradeScheduler {

    private final TrafficRegistry trafficRegistry;

    @Value("${robot.scheduler.map.stop-hold-degrade-millis:600000}")
    private long degradeTimeoutMillis;

    @Scheduled(fixedDelay = 30_000)
    public void degradeStale() {
        try {
            List<String> degraded = trafficRegistry.degradeStaleStopHolds(degradeTimeoutMillis);
            if (!degraded.isEmpty()) {
                log.warn("停止确认超时降级（释放冻结预约，保留驻留，切图不再阻塞）: robots={}", degraded);
            }
        } catch (RuntimeException e) {
            log.warn("停止确认降级扫描失败（下轮重试）: {}", e.getMessage());
        }
    }
}
