package com.zioneer.robotscheduler.rms.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zioneer.robotscheduler.core.fleet.ActivityCommand;
import com.zioneer.robotscheduler.core.fleet.NavigateCommand;
import com.zioneer.robotscheduler.core.fleet.StopCommand;
import com.zioneer.robotscheduler.core.fleet.TaskControlCommand;
import com.zioneer.robotscheduler.rms.client.api.RmfApi;
import com.zioneer.robotscheduler.rms.client.model.RmsAdminRobotPage;
import com.zioneer.robotscheduler.rms.client.model.RmsCommandBody;
import com.zioneer.robotscheduler.rms.client.model.RmsCommandResult;
import com.zioneer.robotscheduler.rms.client.model.RmsEnvelope;
import com.zioneer.robotscheduler.rms.client.model.RmsInventoryPage;
import com.zioneer.robotscheduler.rms.client.model.RmsInventoryRobot;
import com.zioneer.robotscheduler.rms.client.model.RmsRobotStatus;
import com.zioneer.robotscheduler.rms.client.model.RmsStatusPage;
import com.zioneer.robotscheduler.rms.client.model.request.CommandExtrasRequest;
import com.zioneer.robotscheduler.rms.client.model.request.NavigateRequest;
import com.zioneer.robotscheduler.rms.client.model.request.StartActivityRequest;
import com.zioneer.robotscheduler.rms.client.model.request.StopRequest;
import com.zioneer.robotscheduler.rms.config.RobotManagementProperties;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import retrofit2.Call;
import retrofit2.Response;
import retrofit2.Retrofit;
import retrofit2.converter.jackson.JacksonConverterFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * RMS HTTP 客户端默认实现（Retrofit2 + OkHttp，请求/响应全部业务 bean）。
 *
 * <p>行为对齐原 fleet adapter 的 RobotAPI：
 * 网络错误（IOException/超时）→ RETRYABLE；命令接口按 data.accepted/retriable/result_code 归一三态；
 * 响应信封双兼容 {status,msg,data} 与 {success,data}，列表 data 兼容数组与 {robots:[...]} 两形态。</p>
 *
 * <p>超时收敛在 OkHttp（connect/read 按 properties）——无超时的请求 hang 住会冻结 1Hz 状态轮询。</p>
 */
@Slf4j
public class HttpRobotManagementClient implements RobotManagementClient {

    private final RobotManagementProperties properties;
    private final ObjectMapper objectMapper;
    private final RmfApi api;

    public HttpRobotManagementClient(RobotManagementProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        OkHttpClient httpClient = new OkHttpClient.Builder()
                .connectTimeout((long) (properties.getConnectTimeoutSeconds() * 1000), TimeUnit.MILLISECONDS)
                .readTimeout((long) (properties.getReadTimeoutSeconds() * 1000), TimeUnit.MILLISECONDS)
                .build();
        // baseUrl 尾斜杠归一（Retrofit 契约；带路径前缀的 baseUrl 如
        // https://host/robot-management-service 拼相对路径 api/v1/... 语义与旧 RestClient 一致）
        String baseUrl = properties.getBaseUrl();
        Retrofit retrofit = new Retrofit.Builder()
                .baseUrl(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/")
                .client(httpClient)
                .addConverterFactory(JacksonConverterFactory.create(objectMapper))
                .build();
        this.api = retrofit.create(RmfApi.class);
    }

    @Override
    public List<RmsInventoryRobot> fetchInventory(String fleetName) {
        RmsEnvelope<RmsInventoryPage> envelope = requireValidEnvelope(
                executeQuery("inventory", api.inventory(fleetName)), "inventory");
        RmsInventoryPage page = envelope == null ? null : envelope.getData();
        return page == null ? List.of() : page.getRobots();
    }

    @Override
    public List<RmsRobotStatus> fetchStatus(String fleetName, String robotName) {
        // robotName 为空 → null，Retrofit 自动省略 query 参数（对齐旧 uriBuilder 条件拼参）
        String query = robotName == null || robotName.isBlank() ? null : robotName;
        try {
            RmsEnvelope<RmsStatusPage> envelope = requireValidEnvelope(
                    executeQuery("status", api.fleetStatus(fleetName, query)), "status");
            // 报文追踪只打带回执的帧（completed_commands 非空 = 命令完成/任务结果）；
            // 纯状态帧（位置/电量心跳）静默，避免 1Hz 噪音淹没关键消息
            if (envelope != null && envelope.getData() != null && hasCompletedCommands(envelope.getData())) {
                traceIn("GET /fleets/" + fleetName + "/status 数据帧(带回执)", envelope);
            }
            return envelope == null || envelope.getData() == null ? List.of() : envelope.getData().getRobots();
        } catch (RmsUnavailableException e) {
            throw e;
        }
    }

    @Override
    public Map<String, String> fetchRobotNameMap() {
        Map<String, String> map = new HashMap<>();
        for (RmsAdminRobotPage.RmsAdminRobot item : fetchAdminRobots()) {
            if (notBlank(item.getRobotCode()) && notBlank(item.getRobotName())) {
                map.put(item.getRobotCode(), item.getRobotName());
            }
        }
        return map;
    }

    @Override
    public Map<String, String> fetchRobotMapCodeMap() {
        Map<String, String> map = new HashMap<>();
        for (RmsAdminRobotPage.RmsAdminRobot item : fetchAdminRobots()) {
            String mapCode = notBlank(item.getCurrentMapCode()) ? item.getCurrentMapCode()
                    : item.getCurrentMapName();
            if (notBlank(item.getRobotCode()) && notBlank(mapCode)) {
                map.put(item.getRobotCode(), mapCode);
            }
        }
        return map;
    }

    @Override
    public Map<String, RobotProfile> fetchRobotProfiles() {
        Map<String, RobotProfile> map = new HashMap<>();
        for (RmsAdminRobotPage.RmsAdminRobot item : fetchAdminRobots()) {
            if (!notBlank(item.getRobotCode())) {
                continue;
            }
            String mapCode = notBlank(item.getCurrentMapCode()) ? item.getCurrentMapCode()
                    : item.getCurrentMapName();
            // 本体充电标记：robot_status.battery[0].is_charging（离线机器人为空结构）
            Boolean charging = null;
            List<RmsAdminRobotPage.BatterySnapshot> battery = item.getRobotStatus() == null
                    ? List.of() : item.getRobotStatus().getBattery();
            if (!battery.isEmpty() && battery.get(0).getIsCharging() != null) {
                charging = battery.get(0).getIsCharging();
            }
            map.put(item.getRobotCode(), new RobotProfile(mapCode, charging));
        }
        return map;
    }

    @Override
    public RmsCommandResult navigate(NavigateCommand command) {
        NavigateRequest body = new NavigateRequest(String.valueOf(command.cmdId()), command.mapName(),
                new NavigateRequest.Destination(command.target().x(), command.target().y(),
                        command.target().yaw()),
                command.speedLimit(), command.description());
        return postCommand(command.robotCode(), "navigate", body, command.cmdId(), true);
    }

    @Override
    public RmsCommandResult startActivity(ActivityCommand command) {
        StartActivityRequest body = new StartActivityRequest(String.valueOf(command.cmdId()),
                wireChargeActivity(command.activity(), command.description(),
                        properties.getChargeActivityName()),
                command.label(), command.description());
        // 旧栈语义：start-activity 默认不可重试（retriable=false）
        return postCommand(command.robotCode(), "start-activity", body, command.cmdId(), false);
    }

    /**
     * 充电动作线上模板标识：机器人侧按模板 code（服务器创建模板时生成的唯一号，如
     * auto-goto-charge101）查模板，不是按固定类型 charge——优先取任务流传入的
     * task_template_code，无 code 时用配置兜底；非充电动作原样透传。
     * 注意：description.task_template_type 是固定类型语义（恒 charge），不做改写。
     */
    static String wireChargeActivity(String activity, Map<String, Object> description,
                                     String fallbackChargeActivity) {
        if (!"charge".equals(activity)) {
            return activity;
        }
        Object code = description == null ? null : description.get("task_template_code");
        if (code instanceof String templateCode && !templateCode.isBlank()) {
            return templateCode;
        }
        return fallbackChargeActivity == null || fallbackChargeActivity.isBlank()
                ? activity : fallbackChargeActivity;
    }

    @Override
    public RmsCommandResult stop(StopCommand command) {
        StopRequest body = new StopRequest(String.valueOf(command.runningCmdId()),
                String.valueOf(command.stopCmdId()), command.bodyTaskId());
        return postCommand(command.robotCode(), "stop", body, command.stopCmdId(), true);
    }

    @Override
    public RmsCommandResult pauseTask(TaskControlCommand command) {
        CommandExtrasRequest body = new CommandExtrasRequest(String.valueOf(command.cmdId()), command.params());
        return postCommand(command.robotCode(), "pause-task", body, command.cmdId(), true);
    }

    @Override
    public RmsCommandResult resumeTask(TaskControlCommand command) {
        CommandExtrasRequest body = new CommandExtrasRequest(String.valueOf(command.cmdId()), command.params());
        return postCommand(command.robotCode(), "resume-task", body, command.cmdId(), true);
    }

    @Override
    public RmsCommandResult ackCompletion(String robotCode, String completionId) {
        long startNanos = System.nanoTime();
        try {
            // Retrofit execute 对 HTTP 非 2xx 不抛异常（返回 isSuccessful=false 的 Response）
            Response<Void> response = api.ackCompletion(robotCode, completionId).execute();
            if (response.isSuccessful()) {
                log.info("RMS 请求: POST /robots/{}/completions/{}/ack -> 2xx cost={}ms", robotCode, completionId,
                        (System.nanoTime() - startNanos) / 1_000_000);
                return RmsCommandResult.accepted(Map.of());
            }
            String errorBody = errorBodyText(response);
            log.warn("RMS 请求: POST /robots/{}/completions/{}/ack -> HTTP {} cost={}ms", robotCode,
                    completionId, response.code(), (System.nanoTime() - startNanos) / 1_000_000);
            return RmsCommandResult.impossible("ack rejected: HTTP " + response.code()
                    + (errorBody == null ? "" : " body=" + errorBody));
        } catch (IOException e) {
            log.warn("RMS 请求: POST /robots/{}/completions/{}/ack -> 网络错误 {} cost={}ms", robotCode,
                    completionId, e.getMessage(), (System.nanoTime() - startNanos) / 1_000_000);
            return RmsCommandResult.retryable("ack network error: " + e.getMessage());
        }
    }

    private RmsCommandResult postCommand(String robotCode, String action, Object body,
                                         int cmdId, boolean defaultRetriable) {
        long startNanos = System.nanoTime();
        traceOut("POST /robots/" + robotCode + "/" + action, body);
        try {
            Response<RmsEnvelope<RmsCommandBody>> response = dispatchCommand(robotCode, action, body);
            if (!response.isSuccessful()) {
                throw new HttpError(response.code(), errorBodyText(response));
            }
            RmsEnvelope<RmsCommandBody> envelope = response.body();
            traceIn("POST /robots/" + robotCode + "/" + action + " 响应", envelope);
            RmsCommandBody data = commandBody(envelope);
            // stop 的幂等成功语义（真机契约）：无活动任务（NO_ACTIVE_TASK）或本体任务已终态
            // （BODY_STOP_TASK_REJECTED + already failed/finished/canceled——无可停之物，等价于已停止）；
            // 若不识别会陷入 5s 重发 stop 死循环，交通占用永久保留、机器人不可派发。
            boolean idempotentStop = "stop".equals(action) && data != null && ((
                    "NO_ACTIVE_TASK".equals(data.getResultCode()))
                    || ("BODY_STOP_TASK_REJECTED".equals(data.getResultCode())
                        && data.getRejectReason() != null
                        && data.getRejectReason().toLowerCase().contains("already")));
            RmsCommandResult result = idempotentStop
                    ? RmsCommandResult.accepted(Map.of("no_active_task", true))
                    : toCommandResult(data, defaultRetriable);
            // 命令级访问日志（navigate/start-activity/stop/pause/resume/ack 低频，全量 INFO；
            // 定时轮询的 inventory/status 不在此出口，不打）
            log.info("RMS 请求: POST /robots/{}/{} cmd_id={} -> {}{} cost={}ms", robotCode, action,
                    cmdId, result.isAccepted() ? "accepted" : "rejected",
                    result.isAccepted() ? "" : " detail=" + result.getMessage(),
                    (System.nanoTime() - startNanos) / 1_000_000);
            return result;
        } catch (HttpError e) {
            log.warn("RMS 请求: POST /robots/{}/{} cmd_id={} -> HTTP {} body={} cost={}ms", robotCode, action,
                    cmdId, e.code, e.body, (System.nanoTime() - startNanos) / 1_000_000);
            return RmsCommandResult.impossible(action + " rejected: HTTP " + e.code
                    + (e.body == null ? "" : " body=" + e.body));
        } catch (IOException e) {
            // 网络/超时错误统一按可重试处理（对齐旧栈）
            log.warn("RMS 请求: POST /robots/{}/{} cmd_id={} -> 网络错误 {} cost={}ms", robotCode, action,
                    cmdId, e.getMessage(), (System.nanoTime() - startNanos) / 1_000_000);
            return RmsCommandResult.retryable(action + " network error: " + e.getMessage());
        }
    }

    private Response<RmsEnvelope<RmsCommandBody>> dispatchCommand(String robotCode, String action, Object body)
            throws IOException {
        if (body instanceof NavigateRequest request) {
            return api.navigate(robotCode, request).execute();
        }
        if (body instanceof StartActivityRequest request) {
            return api.startActivity(robotCode, request).execute();
        }
        if (body instanceof StopRequest request) {
            return api.stop(robotCode, request).execute();
        }
        if (body instanceof CommandExtrasRequest request) {
            return "pause-task".equals(action)
                    ? api.pauseTask(robotCode, request).execute()
                    : api.resumeTask(robotCode, request).execute();
        }
        throw new IllegalArgumentException("unsupported command body: " + action);
    }

    /** 查询类请求执行：网络/HTTP 错误统一抛 RmsUnavailableException（调用方保持上一帧镜像）。 */
    private <T> T executeQuery(String what, Call<T> call) {
        try {
            Response<T> response = call.execute();
            if (!response.isSuccessful()) {
                String errorBody = errorBodyText(response);
                log.warn("RMS {} request failed, HTTP {} {}", what, response.code(), errorBody);
                throw new RmsUnavailableException(
                        "RMS " + what + " request failed: HTTP " + response.code()
                                + (errorBody == null ? "" : " " + errorBody), null);
            }
            return response.body();
        } catch (IOException e) {
            log.warn("RMS {} request failed, error={}", what, e.getMessage());
            throw new RmsUnavailableException("RMS " + what + " request failed: " + e.getMessage(), e);
        }
    }

    /**
     * 查询信封错误校验：HTTP 200 但 status 非 0 且 data 缺失 = RMS 服务级错误（实测过载风暴形态
     * {"status":15000,"msg":"服务器内部错误","data":null}），必须按不可用抛出而不是当空结果——
     * 误当空车队会让镜像把全队判假离线、连锁杀任务。status 缺省（裸 data 兼容形态）与
     * status=0 不受影响；带 data 的非 0 信封按业务数据放行（命令端点契约由 data 决定）。
     */
    private <T extends RmsEnvelope<?>> T requireValidEnvelope(T envelope, String what) {
        if (envelope != null && envelope.getStatus() != null && envelope.getStatus() != 0
                && envelope.getData() == null) {
            log.warn("RMS {} request failed, envelope status={} msg={}", what,
                    envelope.getStatus(), envelope.getMsg());
            throw new RmsUnavailableException("RMS " + what + " query failed: envelope status="
                    + envelope.getStatus() + (envelope.getMsg() == null ? "" : " " + envelope.getMsg()), null);
        }
        return envelope;
    }

    /** 管理清单查询（供 nameMap/mapCodeMap/profiles 三个消费方），任何失败仅告警返回空列表。 */
    private List<RmsAdminRobotPage.RmsAdminRobot> fetchAdminRobots() {
        try {
            RmsEnvelope<RmsAdminRobotPage> envelope = requireValidEnvelope(
                    executeQuery("robots", api.adminRobots(1, 200)), "robots");
            RmsAdminRobotPage page = envelope == null ? null : envelope.getData();
            return page == null ? List.of() : page.getList();
        } catch (RmsUnavailableException e) {
            return List.of();
        }
    }

    /** 裸根兼容：无 data 信封时命令字段在根级（extras 捕获后兜底转换）。 */
    private RmsCommandBody commandBody(RmsEnvelope<RmsCommandBody> envelope) {
        if (envelope == null) {
            return null;
        }
        if (envelope.getData() != null) {
            return envelope.getData();
        }
        if (!envelope.getExtras().isEmpty()) {
            return objectMapper.convertValue(envelope.getExtras(), RmsCommandBody.class);
        }
        return null;
    }

    private RmsCommandResult toCommandResult(RmsCommandBody data, boolean defaultRetriable) {
        if (data == null) {
            return RmsCommandResult.retryable("empty command response");
        }
        boolean accepted = Boolean.TRUE.equals(data.getAccepted());
        boolean retriable = data.getRetriable() != null ? data.getRetriable() : defaultRetriable;
        if (accepted) {
            return RmsCommandResult.accepted(data.getData() == null ? Map.of() : data.getData());
        }
        String message = data.getMessage() != null ? data.getMessage()
                : data.getRejectReason() != null ? data.getRejectReason() : "command not accepted";
        return retriable ? RmsCommandResult.retryable(message) : RmsCommandResult.impossible(message);
    }

    /** 报文级追踪（调试联调对拍，trace-payload 开关；JSON 紧凑单行，不破坏日志换行）。
     *  级别区分方向：出站 >>> INFO（绿），入站 <<< WARN（黄），控制台一眼分清收发。 */
    private void traceOut(String what, Object payload) {
        if (properties.isTracePayload()) {
            log.info("RMS 报文 >>> {}: {}", what, toJsonText(payload));
        }
    }

    private void traceIn(String what, Object payload) {
        if (properties.isTracePayload()) {
            log.warn("RMS 报文 <<< {}: {}", what, toJsonText(payload));
        }
    }

    private String toJsonText(Object payload) {
        if (payload == null) {
            return "null";
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return String.valueOf(payload);
        }
    }

    /** 状态帧是否携带命令完成回执（任一机器人 completed_commands 非空）。 */
    private boolean hasCompletedCommands(RmsStatusPage page) {
        for (RmsRobotStatus robot : page.getRobots()) {
            if (robot.getCompletedCommands() != null && !robot.getCompletedCommands().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String errorBodyText(Response<?> response) {
        try {
            return response.errorBody() == null ? null : response.errorBody().string();
        } catch (IOException e) {
            return null;
        }
    }

    /** HTTP 非 2xx 的内部承载（区别于网络 IOException：命令路径映射 IMPOSSIBLE 而非 RETRYABLE）。 */
    private static final class HttpError extends IOException {

        private final int code;
        private final String body;

        private HttpError(int code, String body) {
            super("HTTP " + code);
            this.code = code;
            this.body = body;
        }
    }
}
