package com.zioneer.robotscheduler.core.fleet;

import java.util.Map;

/**
 * 任务控制命令（端口领域对象）：pause-task / resume-task 共用形态，params 透传本体。
 */
public record TaskControlCommand(String robotCode, int cmdId, Map<String, Object> params) {
}
