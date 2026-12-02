package com.zioneer.robotscheduler.core.traffic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 路网水位门单元测试：计数判据 + 充电豁免在引擎层（本测试覆盖 registry 计数语义）。 */
class WindowGateCapacityTest {

    @Test
    void activeLeaseHolderCount_countsOnlyRobotsWithTaskLeases() {
        InMemoryTrafficRegistry registry = new InMemoryTrafficRegistry();
        assertThat(registry.activeLeaseHolderCount()).isZero();

        // 驻留不算持窗（静止机器人在路上不算"在场窗口"——水位门限的是任务流量）
        registry.updateDwell("R-IDLE", "P1", null);
        assertThat(registry.activeLeaseHolderCount()).isZero();

        // 任务租约（段）算一台
        registry.tryAcquire("R-A", List.of("PATH#P1-P2"), java.util.Set.of(),
                java.time.Duration.ofMinutes(30));
        assertThat(registry.activeLeaseHolderCount()).isEqualTo(1);

        // 任务租约（仅点，无段——无图模式单点预约）也算一台
        registry.tryAcquire("R-B", List.of(), java.util.Set.of("P9"),
                java.time.Duration.ofMinutes(30));
        assertThat(registry.activeLeaseHolderCount()).isEqualTo(2);

        // 停止确认的车（retainUntilStopped 后租约保留）仍算在场——物理上还在路上
        registry.retainUntilStopped("R-A", "test");
        assertThat(registry.activeLeaseHolderCount()).isEqualTo(2);

        // 停止确认收口后（接受→确认→释放全部转驻留）不再计数
        registry.markStopAccepted("R-A");
        assertThat(registry.confirmStopped("R-A", "P1", null)).isTrue();
        // R-A 停止确认时租约被清（stopHolds 语义：释放全部+转驻留），只留 R-B
        assertThat(registry.activeLeaseHolderCount()).isEqualTo(1);
    }
}
