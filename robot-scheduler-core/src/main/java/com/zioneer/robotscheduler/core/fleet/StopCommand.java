package com.zioneer.robotscheduler.core.fleet;

/**
 * 停止命令（端口领域对象）：bodyTaskId 为空时表示停止当前活动（RMS 契约，
 * 未知业务任务 ID 会导致 RMS 拒绝）。
 */
public record StopCommand(String robotCode, int runningCmdId, int stopCmdId, String bodyTaskId) {
}
