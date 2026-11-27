package com.zioneer.robotscheduler.core.dispatch.request;

/**
 * GET /scheduler/rmf/tasks 查询条件。
 */
public record ListTasksQuery(String robotCode, boolean executionFinal, String status, int limit, boolean verbose) {
}
