package com.zioneer.robotscheduler.core.dispatch.request;

import java.util.List;

/**
 * POST /scheduler/assign-task 业务请求：记录任务流占用的机器人。
 */
public record AssignTaskCommand(String taskflowId, List<String> taskTemplateTypeList, String robotCode,
                                String robotType, String robotGroup, String navPointStart, Integer priority) {
}
