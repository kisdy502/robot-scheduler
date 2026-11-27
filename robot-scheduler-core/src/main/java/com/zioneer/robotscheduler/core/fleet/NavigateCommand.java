package com.zioneer.robotscheduler.core.fleet;

import java.util.Map;

/**
 * 导航命令（端口领域对象）：目标点坐标原样透传，导航由机器人本体完成；
 * speedLimit 为 m/s（null = 不限）；description 为对账字段（rmf_task_id/taskflow_id 等，禁止模板字段）。
 *
 * <p>加字段只改本 record，网关/客户端签名不动。</p>
 */
public record NavigateCommand(String robotCode, int cmdId, String mapName,
                               RobotPose target, Double speedLimit,
                               Map<String, Object> description) {
}
