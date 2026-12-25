package com.zioneer.robotscheduler.core.fleet;

import com.zioneer.robotscheduler.common.scheduler.SchedulerConstants;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 车队轮询配置（对齐旧栈 yaml 的 robot_state_update_frequency / robot_inventory_update_frequency / stale_after）。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "robot.scheduler.fleet")
public class FleetPollingProperties {

    /** 状态轮询周期（毫秒），旧栈部署默认 1Hz。 */
    private long stateIntervalMillis = SchedulerConstants.ROBOT_STATE_UPDATE_INTERVAL_MILLIS;

    /** 清单轮询周期（毫秒），旧栈部署默认 0.1Hz。 */
    private long inventoryIntervalMillis = SchedulerConstants.ROBOT_INVENTORY_UPDATE_INTERVAL_MILLIS;

    /** 机器人状态过期阈值（秒）：超过未收到有效帧则临时下线。 */
    private double staleAfterSeconds = SchedulerConstants.ROBOT_STATE_STALE_AFTER_SECONDS;

    /** 离图告警限频（秒）。 */
    private double offGraphWarningIntervalSeconds = 30.0;

    /**
     * 位置冻结告警阈值（秒）：坐标完全未变超过该时长且任务执行中（mode=running）时告警。
     * 默认 360s 大于交通等待上限（300s），排队等待不误报；真实 SLAM 馈送即使静止也有噪声，
     * 比特级长期不变 = 上游位置上报链路疑似冻结（RMS 位置冻结事故的调度侧哨兵）。
     */
    private double positionFrozenWarnSeconds = 360.0;

    /**
     * 车队链路降级宽限（秒）：状态轮询连续无数据且全队帧停更时，暂缓 stale 下线扫册——
     * 全队同时静默是 RMS 链路故障的签名而非全体机器人失联，保住在途任务（链路恢复帧续更后自然续跑）；
     * 超过上限仍收敛为下线，链路长期不可用时要给任务明确终态。默认 600s。
     */
    private double linkDegradeMaxStaleSeconds = 600.0;

    /**
     * RMS 声明离线确认窗（秒）：rmsOffline 持续观测满该时长才执行失联保留/弃导航——
     * 真实停机只是延迟收尾（期间立即不可派发），在线判定抖动（RMS 过载下实测整队翻转）
     * 不再触发交通保留 + 任务连锁失败。默认 30s。
     */
    private double rmsOfflineConfirmSeconds = 30.0;

    /**
     * RMS 地图编码 → 调度地图 floorId 映射（如 L1=F1）；
     * 空表示 RMS map_name 与 floorId 一致，直接透传。
     */
    private Map<String, String> mapNameMapping = Map.of();

    public String resolveFloorId(String rmsMapName) {
        if (rmsMapName == null || rmsMapName.isBlank()) {
            return null;
        }
        return mapNameMapping.getOrDefault(rmsMapName, rmsMapName);
    }
}
