package com.zioneer.robotscheduler.core.fleet;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 写时复制纪律回归：发布后实例冻结、update 原子发布、并发读不撕裂
 * （原地修改发布实例时，并发读者会看到"半个新帧半个旧帧"的中间态）。
 */
class FleetStateMirrorTest {

    // update 发布新实例：发布前取得的旧引用不再被后续修改影响（冻结语义，跨线程读取安全）
    @Test
    void updatePublishesNewInstance_andFreezesPrevious() {
        FleetStateMirror mirror = new FleetStateMirror();
        RobotSnapshot original = new RobotSnapshot();
        original.setRobotCode("R1");
        original.setMode("idle");
        mirror.upsert(original);

        RobotSnapshot published = mirror.update("R1", prev -> {
            prev.setMode("running");
            return prev;
        });

        assertThat(published).isNotSameAs(original);
        assertThat(published.getMode()).isEqualTo("running");
        assertThat(original.getMode()).isEqualTo("idle");
        assertThat(mirror.find("R1").orElseThrow().getMode()).isEqualTo("running");
    }

    // update 放弃修改（返回 null）：已有条目保持原值；不存在的键不产生新条目
    @Test
    void updateReturningNull_keepsCurrentAndSkipsAbsent() {
        FleetStateMirror mirror = new FleetStateMirror();
        assertThat(mirror.update("absent", prev -> null)).isNull();
        assertThat(mirror.find("absent")).isEmpty();

        RobotSnapshot original = new RobotSnapshot();
        original.setRobotCode("R1");
        original.setMode("idle");
        mirror.upsert(original);
        mirror.update("R1", prev -> null);
        assertThat(mirror.find("R1").orElseThrow()).isSameAs(original);
    }

    // copyOf 独立性：副本修改不影响源实例（引擎/门面在副本上改字段的前提）
    @Test
    void copyOf_isIndependentOfSource() {
        RobotSnapshot source = new RobotSnapshot();
        source.setRobotCode("R1");
        source.setX(1);
        source.setY(2);
        source.setCompletedCommands(java.util.List.of(java.util.Map.of("cmd", 1)));

        RobotSnapshot copy = RobotSnapshot.copyOf(source);
        copy.setRobotCode("R2");
        copy.setX(99);
        copy.setCompletedCommands(java.util.List.of());

        assertThat(source.getRobotCode()).isEqualTo("R1");
        assertThat(source.getX()).isEqualTo(1);
        assertThat(source.getCompletedCommands()).hasSize(1);
        assertThat(copy.getCompletedCommands()).isEmpty();
    }

    // 撕裂读回归：并发 update 与并发读，读者读到的 x/y 恒为同一世代（写时复制下不可能出现世代错配）
    @Test
    void concurrentUpdateAndRead_neverObservesTornState() throws Exception {
        FleetStateMirror mirror = new FleetStateMirror();
        RobotSnapshot initial = new RobotSnapshot();
        initial.setRobotCode("R1");
        initial.setX(0);
        initial.setY(0);
        mirror.upsert(initial);

        AtomicBoolean torn = new AtomicBoolean(false);
        try (ExecutorService readers = Executors.newFixedThreadPool(4)) {
            ArrayList<Future<?>> futures = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                futures.add(readers.submit(() -> {
                    while (!Thread.currentThread().isInterrupted()) {
                        RobotSnapshot read = mirror.find("R1").orElseThrow();
                        if (read.getX() != read.getY()) {
                            torn.set(true);
                        }
                    }
                }));
            }
            for (int i = 1; i <= 20_000; i++) {
                final int generation = i;
                mirror.update("R1", prev -> {
                    prev.setX(generation);
                    prev.setY(generation);
                    return prev;
                });
            }
            for (Future<?> reader : futures) {
                reader.cancel(true);
            }
        }
        assertThat(torn).as("并发读者不得观察到 x/y 世代错配（撕裂读）").isFalse();
    }
}
