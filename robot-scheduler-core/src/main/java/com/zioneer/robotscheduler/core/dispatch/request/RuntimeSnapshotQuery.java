package com.zioneer.robotscheduler.core.dispatch.request;

/**
 * GET /runtime/fleets/snapshot 查询条件。
 */
public record RuntimeSnapshotQuery(String sceneCode, String fleetName, String rmfLevel, int taskLimit) {
}
