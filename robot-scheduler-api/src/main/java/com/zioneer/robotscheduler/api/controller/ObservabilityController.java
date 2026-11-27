package com.zioneer.robotscheduler.api.controller;

import com.zioneer.robotscheduler.api.dto.ActiveRouteRow;
import com.zioneer.robotscheduler.api.dto.ChargerRow;
import com.zioneer.robotscheduler.api.dto.ExternalActivityRow;
import com.zioneer.robotscheduler.api.dto.RobotEventRow;
import com.zioneer.robotscheduler.api.dto.TaskHistoryRow;
import com.zioneer.robotscheduler.api.dto.TrafficEventRow;
import com.zioneer.robotscheduler.api.dto.TrafficOccupationData;
import com.zioneer.robotscheduler.common.core.result.PageResult;
import com.zioneer.robotscheduler.common.core.result.Result;
import com.zioneer.robotscheduler.core.charger.ChargerPoolPort;
import com.zioneer.robotscheduler.core.traffic.ActiveRouteRegistry;
import com.zioneer.robotscheduler.core.traffic.TrafficRegistry;
import com.zioneer.robotscheduler.core.repository.TaskStateRecord;
import com.zioneer.robotscheduler.core.repository.TaskStateRecordRepository;
import com.zioneer.robotscheduler.persistence.repository.DbTrafficEventSink;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 调度观测接口（内部管理：任务历史/交通审计/充电桩/占用快照，Result 信封分页）。
 *
 * <p>行结构全部定型为响应 bean；cancellation/detail/inspection_result/result_report 等
 * 外部载荷镜像字段保留 Map（jsonb 原样透出，结构随上游事件变化）。</p>
 */
@Tag(name = "调度观测")
@RestController
@RequestMapping("/api/v1/observability")
@RequiredArgsConstructor
public class ObservabilityController {

    private final TaskStateRecordRepository taskStateRecordRepository;
    private final com.zioneer.robotscheduler.core.repository.TaskRecordRepository taskRecordRepository;
    private final DbTrafficEventSink trafficEventSink;
    private final ChargerPoolPort chargerPool;
    private final TrafficRegistry trafficRegistry;
    private final ActiveRouteRegistry routeRegistry;
    private final com.zioneer.robotscheduler.core.repository.RobotEventRepository robotEventRepository;
    private final com.zioneer.robotscheduler.core.repository.ExternalActivityRepository externalActivityRepository;

    @Operation(summary = "任务历史分页查询（含失败原因 message；重启不丢）")
    @GetMapping("/tasks")
    public Result<PageResult<TaskHistoryRow>> taskHistory(
            @Parameter(description = "机器人编码") @RequestParam(name = "robot_code", required = false) String robotCode,
            @Parameter(description = "状态：queued/underway/completed/failed/canceled")
            @RequestParam(name = "status", required = false) String status,
            @Parameter(description = "类别：go_to_place/quality_inspection/charge…")
            @RequestParam(name = "category", required = false) String category,
            @RequestParam(name = "page_num", required = false, defaultValue = "1") int pageNum,
            @RequestParam(name = "page_size", required = false, defaultValue = "20") int pageSize) {
        int safePage = Math.max(1, pageNum);
        int safeSize = Math.min(Math.max(1, pageSize), 200);
        long total = taskStateRecordRepository.count(robotCode, status, category);
        List<TaskHistoryRow> list = taskStateRecordRepository
                .findPage(robotCode, status, category, (safePage - 1) * safeSize, safeSize)
                .stream().map(this::toRow).toList();
        enrichRequestPayload(list);
        return Result.ok(PageResult.of(list, total, safePage, safeSize));
    }

    @Operation(summary = "交通事件审计分页（占用/释放记录）")
    @GetMapping("/traffic/events")
    public Result<PageResult<TrafficEventRow>> trafficEvents(
            @Parameter(description = "机器人编码") @RequestParam(name = "robot_code", required = false) String robotCode,
            @Parameter(description = "ACQUIRE/RELEASE") @RequestParam(name = "action", required = false) String action,
            @RequestParam(name = "page_num", required = false, defaultValue = "1") int pageNum,
            @RequestParam(name = "page_size", required = false, defaultValue = "20") int pageSize) {
        int safePage = Math.max(1, pageNum);
        int safeSize = Math.min(Math.max(1, pageSize), 200);
        long total = trafficEventSink.count(robotCode, action);
        List<TrafficEventRow> list = trafficEventSink.findPage(robotCode, action, safePage, safeSize)
                .stream().map(entity -> {
                    TrafficEventRow row = new TrafficEventRow();
                    row.setId(String.valueOf(entity.getId()));
                    row.setRobotCode(entity.getRobotCode());
                    row.setAction(entity.getAction());
                    row.setResourceId(entity.getResourceId());
                    row.setDetail(entity.getDetail());
                    row.setCreatedAt(entity.getCreatedAt() == null ? null
                            : entity.getCreatedAt().toEpochMilli());
                    return row;
                }).toList();
        return Result.ok(PageResult.of(list, total, safePage, safeSize));
    }

    @Operation(summary = "交通占用实时快照（当前谁占哪些资源）")
    @GetMapping("/traffic/occupation")
    public Result<TrafficOccupationData> occupation() {
        TrafficOccupationData data = new TrafficOccupationData();
        data.setOccupiedSegments(trafficRegistry.occupiedSegments());
        data.setOccupiedWaypoints(trafficRegistry.occupiedWaypoints());
        data.setByRobot(trafficRegistry.occupationSnapshot());
        return Result.ok(data);
    }

    @Operation(summary = "活动路线快照（各机器人当前任务的规划途经点序列，可视化数据源）")
    @GetMapping("/routes")
    public Result<List<ActiveRouteRow>> activeRoutes() {
        List<ActiveRouteRow> list = routeRegistry.snapshot().stream().map(route -> {
            ActiveRouteRow row = new ActiveRouteRow();
            row.setRobotCode(route.robotCode());
            row.setTaskId(route.taskId());
            row.setFloorId(route.floorId());
            row.setProgress(route.progressIndex());
            row.setTotal(route.waypoints().size());
            row.setWaypoints(route.waypoints().stream().map(wp -> {
                ActiveRouteRow.RoutePoint point = new ActiveRouteRow.RoutePoint();
                point.setId(wp.id());
                point.setX(wp.x());
                point.setY(wp.y());
                return point;
            }).toList());
            row.setUpdatedAt(route.updatedAtMillis());
            return row;
        }).toList();
        return Result.ok(list);
    }

    @Operation(summary = "机器人事件日志（状态/电量/上下线，K8s 式聚合；WARN/ERROR 里程碑独立成行）")
    @GetMapping("/robot-events")
    public Result<PageResult<RobotEventRow>> robotEvents(
            @Parameter(description = "机器人编码") @RequestParam(name = "robot_code", required = false) String robotCode,
            @Parameter(description = "事件类型：MODE/BATTERY/ONLINE") @RequestParam(name = "event_type", required = false) String eventType,
            @Parameter(description = "级别：INFO/WARN/ERROR") @RequestParam(name = "severity", required = false) String severity,
            @RequestParam(name = "page_num", required = false, defaultValue = "1") int pageNum,
            @RequestParam(name = "page_size", required = false, defaultValue = "20") int pageSize) {
        int safePage = Math.max(1, pageNum);
        int safeSize = Math.min(Math.max(1, pageSize), 200);
        long total = robotEventRepository.count(robotCode, eventType, severity);
        List<RobotEventRow> list = robotEventRepository
                .findPage(robotCode, eventType, severity, (safePage - 1) * safeSize, safeSize)
                .stream().map(event -> {
                    RobotEventRow row = new RobotEventRow();
                    row.setId(String.valueOf(event.getId()));
                    row.setRobotCode(event.getRobotCode());
                    row.setEventType(event.getEventType());
                    row.setReason(event.getReason());
                    row.setSeverity(event.getSeverity());
                    row.setOldValue(event.getOldValue());
                    row.setNewValue(event.getNewValue());
                    row.setMessage(event.getMessage());
                    row.setCount(event.getEventCount());
                    row.setFirstAt(event.getFirstAtMillis());
                    row.setLastAt(event.getLastAtMillis());
                    return row;
                }).toList();
        return Result.ok(PageResult.of(list, total, safePage, safeSize));
    }

    @Operation(summary = "外部动作回执镜像（上层应用直连 RMS 的质检/夹爪等动作结果，按 body_task_id 与移动任务聚合）")
    @GetMapping("/activities")
    public Result<PageResult<ExternalActivityRow>> externalActivities(
            @Parameter(description = "机器人编码") @RequestParam(name = "robot_code", required = false) String robotCode,
            @Parameter(description = "业务任务 ID（task_id）") @RequestParam(name = "task_id", required = false) String taskId,
            @RequestParam(name = "page_num", required = false, defaultValue = "1") int pageNum,
            @RequestParam(name = "page_size", required = false, defaultValue = "50") int pageSize) {
        int safePage = Math.max(1, pageNum);
        int safeSize = Math.min(Math.max(1, pageSize), 200);
        long total = externalActivityRepository.count(robotCode, taskId);
        List<ExternalActivityRow> list = externalActivityRepository
                .findPage(robotCode, taskId, (safePage - 1) * safeSize, safeSize)
                .stream().map(activity -> {
                    ExternalActivityRow row = new ExternalActivityRow();
                    row.setId(String.valueOf(activity.getId()));
                    row.setRobotCode(activity.getRobotCode());
                    row.setBodyTaskId(activity.getBodyTaskId());
                    row.setActionType(activity.getActionType());
                    row.setActionStatus(activity.getActionStatus());
                    row.setResultReport(activity.getResultReport());
                    row.setFailureMsg(activity.getFailureMessage());
                    row.setRobotReportedMs(activity.getRobotReportedMillis());
                    row.setCreatedAt(activity.getCreatedAtMillis());
                    return row;
                }).toList();
        return Result.ok(PageResult.of(list, total, safePage, safeSize));
    }

    @Operation(summary = "充电桩列表（含占用状态）")
    @GetMapping("/chargers")
    public Result<List<ChargerRow>> chargers(
            @Parameter(description = "车队过滤") @RequestParam(name = "fleet_name", required = false) String fleetName) {
        List<ChargerRow> list = chargerPool.list(fleetName).stream().map(charger -> {
            ChargerRow row = new ChargerRow();
            row.setChargerId(charger.getChargerId());
            row.setName(charger.getName());
            row.setWaypoint(charger.getRmfWaypoint());
            row.setRmfLevel(charger.getRmfLevel());
            row.setResourceType(charger.getResourceType());
            row.setStatus(charger.getStatus());
            row.setOccupiedBy(charger.getOccupiedBy());
            row.setEnabled(charger.isEnabled());
            row.setUpdatedAt(charger.getUpdatedAtMillis());
            return row;
        }).toList();
        return Result.ok(list);
    }

    /** 批量补请求报文（t_task_record.payload → 行.request_payload，一次 in 查询避免 N+1）。 */
    private void enrichRequestPayload(List<TaskHistoryRow> rows) {
        List<String> businessIds = rows.stream()
                .map(TaskHistoryRow::getBusinessTaskId)
                .filter(id -> id != null && !id.isBlank())
                .distinct().toList();
        if (businessIds.isEmpty()) {
            return;
        }
        Map<String, Map<String, Object>> payloadByBusinessId = new HashMap<>();
        for (com.zioneer.robotscheduler.core.repository.TaskRecord record
                : taskRecordRepository.findByBusinessTaskIds(businessIds)) {
            if (record.getPayload() != null && !record.getPayload().isEmpty()) {
                payloadByBusinessId.put(record.getBusinessTaskId(), record.getPayload());
            }
        }
        for (TaskHistoryRow row : rows) {
            Map<String, Object> payload = payloadByBusinessId.get(row.getBusinessTaskId());
            if (payload != null) {
                row.setRequestPayload(payload);
            }
        }
    }

    private TaskHistoryRow toRow(TaskStateRecord record) {
        TaskHistoryRow row = new TaskHistoryRow();
        row.setRmfTaskId(record.getRmfTaskId());
        row.setBusinessTaskId(record.getBusinessTaskId());
        row.setRobotCode(record.getRobotCode());
        row.setCategory(record.getCategory());
        row.setStatus(record.getStatus());
        row.setMessage(record.getMessage());
        row.setCancellation(record.getCancellation());
        // 质检结果与动作回执（业务观测核心字段）
        row.setInspectionResult(record.getInspectionResult());
        if (record.getDetail() != null && record.getDetail().get("action_receipt") != null) {
            row.setActionReceipt(record.getDetail().get("action_receipt"));
        }
        row.setDetail(record.getDetail());
        row.setUpdatedAt(record.getUpdatedAtMillis());
        return row;
    }
}
