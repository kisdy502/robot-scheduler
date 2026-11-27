package com.zioneer.robotscheduler.core.dispatch.request;

import java.util.Map;

/**
 * POST /scheduler/goto-place 业务请求：点到点移动（统一移动入口）。
 */
public record GotoPlaceCommand(String taskflowId, String taskId, String robotCode, String navTargetPoint,
                                String robotGroup, String taskTemplateId, String taskTemplateCode,
                                String earliestStartTime, Map<String, Object> parameters) {
}
