package com.zioneer.robotscheduler.core.traffic;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 死锁解环测试：循环等待组检测 → victim 选择（被依赖最深优先）→ 标记注入 → 冷却防抖。
 * 场景来自 2026-12-01 map1201SM 小图实测：单行环上两车各持窗口互锁，
 * 韩立(00132) 等 厉飞雨m(00134)，厉飞雨m 等 韩立——纯互斥永远解不开，必须任务级退让。
 */
class DeadlockResolutionTest {

    private DeadlockMonitor monitorWith(InMemoryTrafficRegistry traffic, WaitIntentRegistry intents) {
        return new DeadlockMonitor(intents, traffic);
    }

    @Test
    void twoRobotCycle_selectsVictimAndNotifiesSink() {
        InMemoryTrafficRegistry traffic = new InMemoryTrafficRegistry();
        WaitIntentRegistry intents = new WaitIntentRegistry();
        DeadlockMonitor monitor = monitorWith(traffic, intents);

        // 韩立持有 P2 段；厉飞雨m 持有 P9 段；互相等对方
        traffic.tryAcquire("R132", List.of("PATH#P2-P3"), java.util.Set.of("P2"),
                java.time.Duration.ofMinutes(30));
        traffic.tryAcquire("R134", List.of("PATH#P9-P10"), java.util.Set.of("P9"),
                java.time.Duration.ofMinutes(30));
        intents.record("R134", "task-134", List.of("PATH#P2-P3"), java.util.Set.of("P2"));
        intents.record("R132", "task-132", List.of("PATH#P9-P10"), java.util.Set.of("P9"));

        AtomicReference<String> failedRobot = new AtomicReference<>();
        AtomicReference<String> failedReason = new AtomicReference<>();
        monitor.setVictimSink((robot, reason) -> {
            failedRobot.set(robot);
            failedReason.set(reason);
            return true;
        });

        List<List<String>> groups = monitor.detect();
        assertThat(groups).hasSize(1);
        assertThat(groups.get(0)).containsExactlyInAnyOrder("R132", "R134");
        assertThat(failedRobot.get()).isIn("R132", "R134");
        assertThat(failedReason.get()).contains("交通死锁");
    }

    @Test
    void mostDependedOnRobotIsVictim() {
        InMemoryTrafficRegistry traffic = new InMemoryTrafficRegistry();
        WaitIntentRegistry intents = new WaitIntentRegistry();
        DeadlockMonitor monitor = monitorWith(traffic, intents);

        // RA 被环内 RB 和环外 RC 两人等（入度 2）→ victim 必须是 RA（释放收益最大）
        traffic.tryAcquire("RA", List.of("PATH#A1-A2"), java.util.Set.of("A1"),
                java.time.Duration.ofMinutes(30));
        traffic.tryAcquire("RB", List.of("PATH#B1-B2"), java.util.Set.of("B1"),
                java.time.Duration.ofMinutes(30));
        intents.record("RA", "task-a", List.of("PATH#B1-B2"), java.util.Set.of("B1"));
        intents.record("RB", "task-b", List.of("PATH#A1-A2"), java.util.Set.of("A1"));
        intents.record("RC", "task-c", List.of("PATH#A1-A2"), java.util.Set.of("A1"));

        AtomicReference<String> failedRobot = new AtomicReference<>();
        monitor.setVictimSink((robot, reason) -> {
            failedRobot.set(robot);
            return true;
        });

        monitor.detect();
        assertThat(failedRobot.get()).isEqualTo("RA");
    }

    @Test
    void victimSelectionRespectsCooldown() {
        InMemoryTrafficRegistry traffic = new InMemoryTrafficRegistry();
        WaitIntentRegistry intents = new WaitIntentRegistry();
        DeadlockMonitor monitor = monitorWith(traffic, intents);

        traffic.tryAcquire("RA", List.of("PATH#A1-A2"), java.util.Set.of("A1"),
                java.time.Duration.ofMinutes(30));
        traffic.tryAcquire("RB", List.of("PATH#B1-B2"), java.util.Set.of("B1"),
                java.time.Duration.ofMinutes(30));
        intents.record("RA", "task-a", List.of("PATH#B1-B2"), java.util.Set.of("B1"));
        intents.record("RB", "task-b", List.of("PATH#A1-A2"), java.util.Set.of("A1"));

        java.util.concurrent.atomic.AtomicInteger fired = new java.util.concurrent.atomic.AtomicInteger();
        monitor.setVictimSink((robot, reason) -> fired.incrementAndGet() >= 0);

        monitor.detect();
        assertThat(fired.get()).isEqualTo(1);
        // 冷却期内再次检测：victim 不重复选（victim 标记需数个重试周期被消费，重复选会扩大死锁损失）
        monitor.detect();
        assertThat(fired.get()).isEqualTo(1);
        assertThat(DeadlockMonitor.RESOLVE_COOLDOWN_MILLIS).isGreaterThanOrEqualTo(90_000);
    }
}
