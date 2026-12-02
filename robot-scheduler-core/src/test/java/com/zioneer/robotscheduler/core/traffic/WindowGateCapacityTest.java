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

    /** 并发入场竞态修复：check-and-acquire 同一临界区，串行登记不击穿上限。 */
    @Test
    void atomicAdmission_preventsConcurrentBreachOfCapacity() throws Exception {
        InMemoryTrafficRegistry registry = new InMemoryTrafficRegistry();
        int capacity = 12;
        java.util.concurrent.atomic.AtomicInteger admitted = new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<Thread> threads = new java.util.ArrayList<>();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < 20; i++) {
            String robot = "R-" + i;
            threads.add(Thread.ofVirtual().start(() -> {
                try { start.await(); } catch (InterruptedException e) { return; }
                if (registry.tryAcquireWithCapacity(robot, List.of("PATH#" + robot), java.util.Set.of(),
                        java.time.Duration.ofMinutes(30), capacity) == TrafficRegistry.ACQUIRED) {
                    admitted.incrementAndGet();
                }
            }));
        }
        start.countDown();
        for (Thread t : threads) t.join(5000);
        assertThat(admitted.get()).as("入场数不得超上限（旧实现实测击穿到 15）").isEqualTo(capacity);
        assertThat(registry.activeLeaseHolderCount()).isEqualTo(capacity);
        assertThat(registry.tryAcquireWithCapacity("R-late", List.of("PATH#late"), java.util.Set.of(),
                java.time.Duration.ofMinutes(30), capacity)).isEqualTo(TrafficRegistry.GATED);
        // 续行判定：取确定在场的一台（20 抢 12 随机，不能假设 R-0 入选）
        String onSite = registry.occupationSnapshot().keySet().iterator().next();
        assertThat(registry.tryAcquireWithCapacity(onSite, List.of("PATH#" + onSite + "-more"), java.util.Set.of(),
                java.time.Duration.ofMinutes(30), capacity)).isEqualTo(TrafficRegistry.ACQUIRED);
    }
}
