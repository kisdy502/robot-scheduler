package com.zioneer.robotscheduler.core.dispatch.request;

import java.util.Map;

/**
 * POST /scheduler/dispatch_task 业务请求：通用任务下发（已废弃保留兼容）。
 */
public record DispatchTaskCommand(String taskflowId, String taskId, String robotCode, String fleetName,
                                   String robotGroup, String taskTemplateId, String taskTemplateCode,
                                   String taskTemplateType, String navStartPoint, String navEndPoint,
                                   String endAction, String earliestStartTime, Map<String, Object> parameters) {
}
