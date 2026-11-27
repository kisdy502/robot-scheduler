package com.zioneer.robotscheduler.core.dispatch.request;

/**
 * POST /scheduler/stop-task 业务请求：取消任务（task_id/rmf_task_id/robot_code 三选一）。
 */
public record StopTaskCommand(String taskId, String rmfTaskId, String robotCode, String reason) {
}
