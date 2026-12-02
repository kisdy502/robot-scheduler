package com.zioneer.robotscheduler.api.service;

import com.zioneer.robotscheduler.core.fleet.TaskAssignmentRegistry;
import com.zioneer.robotscheduler.core.map.MapAttachmentStore;
import com.zioneer.robotscheduler.core.map.MapManager;
import com.zioneer.robotscheduler.core.map.MapMetadata;
import com.zioneer.robotscheduler.core.traffic.TrafficRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 异步切图编排（层次 2——切图从"409 打脸"到"一键受理、后台排空、自动落地"）：
 * 受理（202 + switchId）→ draining（等占用收口、失联 stopHolds 主动降级）
 * → switching（激活新图）→ done / failed（排空超时带阻塞明细）。
 * 用户痛点（2026-12-01 实录）：切图被同步 409 拒绝且失联车 stopHolds 永久卡死门禁，
 * 只能重启或修库。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MapSwitchService {

    public enum Phase { PENDING, DRAINING, SWITCHING, DONE, FAILED }

    public record SwitchState(Phase phase, String message, long acceptedAtMillis,
                              long updatedAtMillis, List<String> blockingRobots) { }

    private final MapManager mapManager;
    private final MapAttachmentStore attachmentStore;
    private final TaskAssignmentRegistry assignmentRegistry;
    private final TrafficRegistry trafficRegistry;
        /** 排空超时（秒）：@Value 注入可覆盖；new 出来的实例（测试/嵌入）用默认 300。 */
    @Value("${robot.scheduler.map.switch-drain-timeout-seconds:300}")
    private volatile long drainTimeoutSeconds = 300;

    private final Map<String, PendingPackage> pendingPackages = new ConcurrentHashMap<>();
    private final Map<String, SwitchState> states = new ConcurrentHashMap<>();

    public record PendingPackage(String metadataJson, String imageHandle, String yamlHandle) { }

    /** 受理切换：立即返回 switchId（202 语义），排空与激活在后台虚拟线程进行。 */
    public String accept(PendingPackage pkg) {
        String switchId = UUID.randomUUID().toString().substring(0, 8);
        long now = System.currentTimeMillis();
        pendingPackages.put(switchId, pkg);
        states.put(switchId, new SwitchState(Phase.PENDING, "切换已受理", now, now, List.of()));
        Thread.ofVirtual().start(() -> run(switchId, pkg));
        return switchId;
    }

    public SwitchState status(String switchId) {
        return states.get(switchId);
    }

    private void update(String switchId, Phase phase, String message, List<String> blockers) {
        SwitchState prev = states.get(switchId);
        long acceptedAt = prev != null ? prev.acceptedAtMillis() : System.currentTimeMillis();
        states.put(switchId, new SwitchState(phase, message, acceptedAt,
                System.currentTimeMillis(), blockers));
    }

    private void run(String switchId, PendingPackage pkg) {
        try {
            update(switchId, Phase.DRAINING, "正在排空运行中的任务与交通占用", List.of());
            if (drain(switchId)) {
                update(switchId, Phase.SWITCHING, "正在激活新地图", List.of());
                MapMetadata metadata = mapManager.activateFromJson(
                        pkg.metadataJson(), pkg.imageHandle(), pkg.yamlHandle());
                update(switchId, Phase.DONE, "已激活 " + metadata.getMapName()
                        + " " + metadata.getVersionInfo().getVersion(), List.of());
            }
        } catch (Exception e) {
            log.warn("异步切图失败: switchId={} error={}", switchId, e.getMessage());
            update(switchId, Phase.FAILED, "切换失败: " + e.getMessage(), List.of());
        } finally {
            pendingPackages.remove(switchId);
        }
    }

    /** 排空：周期检查门禁，超时前主动降级失联 stopHolds（60s 阈值加速收口）。 */
    private boolean drain(String switchId) {
        long deadline = System.currentTimeMillis() + drainTimeoutSeconds * 1000;
        while (System.currentTimeMillis() < deadline) {
            if (!assignmentRegistry.hasExternalOperations()
                    && !trafficRegistry.hasBlockingOccupations()) {
                return true;
            }
            trafficRegistry.degradeStaleStopHolds(60_000);
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                update(switchId, Phase.FAILED, "切换被中断", List.of());
                return false;
            }
        }
        List<String> blockers = trafficRegistry.occupationSnapshot().keySet().stream().sorted().toList();
        update(switchId, Phase.FAILED, String.format("排空超时（%ds），仍有 %d 台占用未收口",
                drainTimeoutSeconds, blockers.size()), blockers);
        return false;
    }
}
