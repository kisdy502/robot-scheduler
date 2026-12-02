package com.zioneer.robotscheduler.boot;

import com.zioneer.robotscheduler.core.task.TaskExecutionEngine;
import com.zioneer.robotscheduler.core.traffic.DeadlockMonitor;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 死锁解环装配：DeadlockMonitor 的 victim 通知接进 TaskExecutionEngine——
 * 检测到循环等待组时选择退让方，引擎在等待重试周期消费标记并失败该任务
 * （retainAndStop 冻结占用成物理障碍，等对方通过后停止确认自动收口）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeadlockResolutionBinder {

    private final TaskExecutionEngine executionEngine;
    private final DeadlockMonitor deadlockMonitor;

    @PostConstruct
    void bind() {
        executionEngine.setDeadlockMonitor(deadlockMonitor);
        log.info("死锁解环已装配: DeadlockMonitor victim -> TaskExecutionEngine 等待循环");
    }
}
