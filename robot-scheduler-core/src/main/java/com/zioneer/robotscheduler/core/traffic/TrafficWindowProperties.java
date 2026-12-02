package com.zioneer.robotscheduler.core.traffic;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 交管分配模型配置（A/B 双模型对比的切换开关）。
 *
 * <p>full-route：整路线全量租约（0.5.0 基线模型）——申请成功即锁全程所有段/点，
 * 安全性最高但满负荷下路线并集覆盖大半路网，容量受限。</p>
 *
 * <p>rolling-window：滚动窗口租约（openTCS DefaultScheduler 同款思想）——
 * 实时只持有当前位置前方 K 段窗口，逐段通过逐段释放、边界扩租；
 * 目标点在受理时提前锁定（保留派单时目标互斥语义，防远程目标被抢导致白走一趟）；
 * 双向车道对向冲突在窗口申请时按其他机器人的活动路线检测，先派发者先行。</p>
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "robot.scheduler.traffic")
public class TrafficWindowProperties {

    /** 分配模型（默认基线 full-route；rolling-window 为 B 线对比模型）。 */
    private AllocationMode allocationMode = AllocationMode.FULL_ROUTE;

    /** 滚动窗口前瞻段数 K：任一时刻实时持有的路段数上限。 */
    private int windowSegments = 2;

    /** 段边界扩租等待上限（秒）：被挡超时后触发绕行重规划，绕无可绕才失败。 */
    private long extendWaitSeconds = 90;

    /**
     * 路网水位门（dispatcher 队列管理）：同时持有滚动窗口的机器人数量上限。
     * 0 = 不限流。超限时新任务在门口排队（使用权保持，不进路网不占资源），
     * 过程事件"路网饱和等待"可见；充电任务豁免（低电车不排队防电量耗尽）。
     * 事前限流与死锁解环（事后止损）互补——openTCS 的 commandsCapacity 同型。
     */
    private int maxConcurrentWindows = 0;

    public void setMaxConcurrentWindows(int max) {
        if (max < 0) {
            throw new IllegalArgumentException("maxConcurrentWindows must be >= 0");
        }
        this.maxConcurrentWindows = max;
    }

    public enum AllocationMode { FULL_ROUTE, ROLLING_WINDOW }

    public void setWindowSegments(int segments) {
        if (segments < 1) {
            throw new IllegalArgumentException("windowSegments must be >= 1");
        }
        this.windowSegments = segments;
    }

    public void setExtendWaitSeconds(long seconds) {
        if (seconds < 1) {
            throw new IllegalArgumentException("extendWaitSeconds must be >= 1");
        }
        this.extendWaitSeconds = seconds;
    }
}
