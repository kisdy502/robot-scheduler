package com.zioneer.robotscheduler.core.fleet;

import java.util.Map;

/**
 * 业务动作命令（端口领域对象）：dock/quality_inspection/charge/swap_battery 等；
 * activity 为线上模板 code，label 为展示名（可空）。
 */
public record ActivityCommand(String robotCode, int cmdId, String activity, String label,
                              Map<String, Object> description) {
}
