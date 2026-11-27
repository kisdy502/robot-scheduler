-- robot-scheduler 1.0 基线：开发阶段 12 个迁移脚本（V1~V12）合并后的最终表结构。
-- 开发中途的字段增删（t_task_state.robot_code/business_task_id、t_robot_runtime 租约列等）、
-- 类型变更（t_charger.compatible_fleets TEXT[]→text、t_traffic_event.resource_id→TEXT）、
-- 废弃表（t_scene_resource_bundle/t_robot_home/t_point，代码已无引用）均已沉淀为本结构。
-- 老库（V1~V12 已应用过）首次执行本模块时用 FLYWAY_BASELINE_ON_MIGRATE=true：
-- flyway 自动 baseline@1 跳过本脚本（结构已是最终态），数据不动；全新库则正常建表。
-- 约定：snake_case、主键 BIGINT（雪花由应用层生成）、时间列 TIMESTAMPTZ、JSON 用 jsonb、软删除 is_deleted。
-- 注意：t_charger 启用语义为"停用不软删除"（软删除行会触发 uk_charger_charger_id 底层唯一约束）。

-- 调度请求记录（对齐旧栈 task_records.json + .archive.jsonl）。
CREATE TABLE IF NOT EXISTS t_task_record (
    id                    BIGINT PRIMARY KEY,
    scheduler_request_id  VARCHAR(64)  NOT NULL,
    business_task_id      VARCHAR(128),
    rmf_task_id           VARCHAR(128),
    category              VARCHAR(64),
    robot_code            VARCHAR(64),
    dispatch_status       VARCHAR(32)  NOT NULL DEFAULT 'published',
    payload               JSONB,
    response              JSONB,
    cancel_request        JSONB,
    message               TEXT,
    scene_code            VARCHAR(64),
    is_abandoned          BOOLEAN      NOT NULL DEFAULT FALSE,
    archived_at           TIMESTAMPTZ,
    created_at            TIMESTAMPTZ,
    updated_at            TIMESTAMPTZ,
    created_by            VARCHAR(64),
    updated_by            VARCHAR(64),
    is_deleted            BOOLEAN      NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_task_record_request_id ON t_task_record (scheduler_request_id);
CREATE INDEX IF NOT EXISTS idx_task_record_business_task_id ON t_task_record (business_task_id);
CREATE INDEX IF NOT EXISTS idx_task_record_rmf_task_id ON t_task_record (rmf_task_id);
CREATE INDEX IF NOT EXISTS idx_task_record_robot_code ON t_task_record (robot_code);
CREATE INDEX IF NOT EXISTS idx_task_record_dispatch_status ON t_task_record (dispatch_status);

-- 任务状态镜像（对齐旧栈 _task_state_records；fork 取消语义标记 cancellation）。
-- rmf_task_id 唯一（镜像只存最新事件，历史事件被覆盖）；robot_code/business_task_id 为观测字段。
CREATE TABLE IF NOT EXISTS t_task_state (
    id                 BIGINT PRIMARY KEY,
    rmf_task_id        VARCHAR(128) NOT NULL,
    status             VARCHAR(32)  NOT NULL,
    category           VARCHAR(64),
    robot_code         VARCHAR(64),
    business_task_id   VARCHAR(128),
    detail             JSONB,
    cancellation       JSONB,
    message            TEXT,
    inspection_result  JSONB,
    updated_at         TIMESTAMPTZ,
    created_at         TIMESTAMPTZ,
    updated_by         VARCHAR(64),
    created_by         VARCHAR(64),
    is_deleted         BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_task_state_rmf_task_id ON t_task_state (rmf_task_id);

-- 充电桩档案（对齐旧栈 chargers.json + charger_pool 内存态）。
-- compatible_fleets 为 text（逗号分隔），不用 PG array（MyBatis String 映射写 array 会报 malformed array literal）。
CREATE TABLE IF NOT EXISTS t_charger (
    id                 BIGINT PRIMARY KEY,
    charger_id         VARCHAR(64)  NOT NULL,
    charger_name       VARCHAR(128),
    rmf_waypoint       VARCHAR(64),
    point_code         VARCHAR(64),
    rmf_level          VARCHAR(64),
    map_code           VARCHAR(64),
    scene_code         VARCHAR(64),
    resource_type      VARCHAR(32)  NOT NULL DEFAULT 'charger',
    connector_type     VARCHAR(64),
    compatible_fleets  TEXT,
    fleet_name         VARCHAR(64),
    status             SMALLINT     NOT NULL DEFAULT 0,
    occupied_by        VARCHAR(64),
    reserved_by        VARCHAR(64),
    enabled            BOOLEAN      NOT NULL DEFAULT TRUE,
    updated_at         TIMESTAMPTZ,
    created_at         TIMESTAMPTZ,
    updated_by         VARCHAR(64),
    created_by         VARCHAR(64),
    is_deleted         BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_charger_charger_id ON t_charger (charger_id);
CREATE INDEX IF NOT EXISTS idx_charger_scene ON t_charger (scene_code);

-- 地图存档（单 json 元数据 + SLAM 地图附件路径；替代并废弃旧栈 scene bundle）。
CREATE TABLE IF NOT EXISTS t_map_metadata (
    id             BIGINT PRIMARY KEY,
    map_name       VARCHAR(128) NOT NULL,
    version        VARCHAR(32)  NOT NULL,
    status         VARCHAR(32)  NOT NULL DEFAULT 'draft',
    metadata_json  TEXT         NOT NULL,
    pgm_path       VARCHAR(512),
    yaml_path      VARCHAR(512),
    activated_at   TIMESTAMPTZ,
    created_at     TIMESTAMPTZ,
    updated_at     TIMESTAMPTZ,
    created_by     VARCHAR(64),
    updated_by     VARCHAR(64),
    is_deleted     BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_map_name_version ON t_map_metadata (map_name, version);
CREATE INDEX IF NOT EXISTS idx_map_activated ON t_map_metadata (activated_at);

-- 交通事件审计（资源占用/释放/等待路线/死锁告警观测）。
-- resource_id 为 TEXT：单次事件可携带整条路线的多个资源 ID，超长拼接 ID 不受长度限制。
CREATE TABLE IF NOT EXISTS t_traffic_event (
    id          BIGINT PRIMARY KEY,
    scene_code  VARCHAR(64),
    robot_code  VARCHAR(64) NOT NULL,
    resource_id TEXT,
    action      VARCHAR(32) NOT NULL,
    detail      JSONB,
    created_at  TIMESTAMPTZ,
    updated_at  TIMESTAMPTZ,
    created_by  VARCHAR(64),
    updated_by  VARCHAR(64),
    is_deleted  BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX IF NOT EXISTS idx_traffic_event_robot ON t_traffic_event (robot_code, created_at);

-- 机器人事件日志（K8s Events 风格 reason 字典去重 + 聚合窗口 + 7 天 GC）。
-- 事件类型：MODE 状态变化 / BATTERY 阈值变化 / ONLINE 上下线 / GRAPH 离图回图 / MAP 地图不一致 /
-- FEED 位置冻结 / USAGE 使用权变更；聚合：同 (robot_code, event_type, reason) 窗口内 count++。
CREATE TABLE IF NOT EXISTS t_robot_event (
  id          BIGINT PRIMARY KEY,
  robot_code  VARCHAR(64)  NOT NULL,
  event_type  VARCHAR(32)  NOT NULL,
  reason      VARCHAR(64)  NOT NULL,
  severity    VARCHAR(16)  NOT NULL,
  old_value   VARCHAR(64),
  new_value   VARCHAR(64),
  message     VARCHAR(512),
  event_count BIGINT       NOT NULL DEFAULT 1,
  first_at    TIMESTAMPTZ  NOT NULL,
  last_at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_robot_event_query ON t_robot_event (robot_code, event_type, last_at DESC);
CREATE INDEX IF NOT EXISTS idx_robot_event_last ON t_robot_event (last_at DESC);

-- 机器人运行时（使用权/外部作业/交通占用/停止确认，供重启恢复；对外接口不变）。
-- owner_since_at/owner_heartbeat_at：使用权租约取得时间与最近心跳（OwnershipWatchdog 孤儿回收依据）。
CREATE TABLE t_robot_runtime (
    robot_code VARCHAR(128) PRIMARY KEY,
    taskflow_id VARCHAR(128) UNIQUE,
    operation_id VARCHAR(192),
    operation_started_at TIMESTAMPTZ,
    completed_taskflow_id VARCHAR(128),
    completed_operation_id VARCHAR(192),
    completed_started_at TIMESTAMPTZ,
    completed_finished_at TIMESTAMPTZ,
    segment_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    waypoint_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    dwell_waypoint_id VARCHAR(192),
    dwell_segment_id VARCHAR(256),
    awaiting_stop BOOLEAN NOT NULL DEFAULT FALSE,
    stop_accepted BOOLEAN NOT NULL DEFAULT FALSE,
    acquired_at TIMESTAMPTZ,
    map_name VARCHAR(192),
    map_version VARCHAR(128),
    last_command_id INTEGER NOT NULL DEFAULT 0,
    scheduler_task_id VARCHAR(128),
    owner_since_at TIMESTAMPTZ,
    owner_heartbeat_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_robot_runtime_operation CHECK (operation_id IS NULL OR
        (taskflow_id IS NOT NULL AND operation_started_at IS NOT NULL)),
    CONSTRAINT ck_robot_runtime_completed CHECK (completed_operation_id IS NULL OR
        (completed_taskflow_id IS NOT NULL AND completed_started_at IS NOT NULL AND completed_finished_at IS NOT NULL)),
    CONSTRAINT ck_robot_runtime_cmd CHECK (last_command_id >= 0),
    CONSTRAINT ck_runtime_execution_owner CHECK (scheduler_task_id IS NULL OR operation_id IS NULL)
);

-- 外部动作镜像存档（观测档案，非编排）：上层应用直连 RMS 下发的动作（启动/夹爪/质检），
-- 由调度在状态帧"顺带"存档（completed_commands 是 RMS 推给调度的回执，不是调度下发的）。
-- 幂等：rms_command_id 去重（上层未 ack 时 RMS 会重复投递）；failure_msg 取 raw_result.data.msg。
CREATE TABLE IF NOT EXISTS t_external_activity (
    id                 BIGINT PRIMARY KEY,
    robot_code         VARCHAR(64)  NOT NULL,
    body_task_id       VARCHAR(128),
    rms_command_id     VARCHAR(64)  NOT NULL,
    action_type        VARCHAR(64),
    action_status      INT,
    result_report      JSONB,
    failure_msg        VARCHAR(512),
    robot_reported_ms  BIGINT,
    finished_at        TIMESTAMPTZ  NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_external_activity_cmd ON t_external_activity (rms_command_id);
CREATE INDEX IF NOT EXISTS idx_external_activity_task ON t_external_activity (body_task_id);
CREATE INDEX IF NOT EXISTS idx_external_activity_robot ON t_external_activity (robot_code, finished_at DESC);
