# robot-scheduler 版本发布说明

> 每条「换环境发布时必须人工执行或核对」的改动当场记录于此，发布前逐项核对。

## 涉及仓库

| 仓库 | 说明 |
|---|---|
| robot-scheduler | 调度服务（本仓库，dev 分支） |
| robot-management-service | 参考其 `robot-management-flyway` 模式（flyway 10.10.0 / pg 驱动 42.7.4） |

## 数据库改动（1.0 基线）

### 引入 robot-scheduler-flyway 模块

- 位置：`robot-scheduler-flyway/`（独立无父 POM，不参与主工程聚合构建）
- Flyway 版本：flyway-maven-plugin **10.10.0** + flyway-database-postgresql 10.10.0 + postgresql **42.7.4**（对齐 RMS）
- history 表：**`robot_scheduler_flyway_history`**（独立新表，与旧 `flyway_schema_history` 并存）
- 基线脚本：`V1__init_scheduler_core.sql` = 开发期 12 个迁移（V1~V12）合并后的最终结构，共 8 张表
  （t_task_record / t_task_state / t_charger / t_map_metadata / t_traffic_event / t_robot_event / t_robot_runtime / t_external_activity）
- 废弃表不进基线：t_scene_resource_bundle / t_robot_home / t_point（代码无引用；老库中原样保留，**不 DROP**）
- 已验证：V1 生成结构与现库列级 diff=0（123 列）、CHECK 约束 4/4、索引 25/25 完全一致

### 发布执行方式（重要）

```bash
# 老库（已有 V1~V12 数据）首次执行必须带 baselineOnMigrate —— V1 被跳过，数据零改动
FLYWAY_BASELINE_ON_MIGRATE=true  # 或 mvn 参数 -Dflyway.baselineOnMigrate=true

mvn -f robot-scheduler-flyway/pom.xml flyway:migrate \
  "-Dflyway.url=jdbc:postgresql://<host>:<port>/<db>" \
  "-Dflyway.user=<user>" "-Dflyway.password=<pwd>" "-Dflyway.baselineOnMigrate=true"

# 全新空库：不带 baselineOnMigrate（V1 正常建表）
```

Docker 方式：构建 robot-scheduler-flyway 镜像（Dockerfile 已含），传 FLYWAY_URL / FLYWAY_USER / FLYWAY_PASSWORD / FLYWAY_BASELINE_ON_MIGRATE 环境变量。

### 验证方式

```sql
-- 期望：老库只有一行 BASELINE@1；新库一行 SQL V1
SELECT version, description, type, success FROM robot_scheduler_flyway_history ORDER BY installed_rank;
-- 对照：业务表行数与迁移前一致（老库数据不动）
SELECT count(*) FROM t_task_record;
-- 旧 history 完整保留（仅历史记录，不再读写）
SELECT count(*) FROM flyway_schema_history;   -- 老库 12
```

### 已执行环境

| 环境 | 时间 | 方式 | 结果 |
|---|---|---|---|
| 本地 dev（robot-postgres/scheduler_service） | 2026-11-27 | migrate + baselineOnMigrate | baseline@1，8 张业务表行数零变化，备份 `C:\Users\think\AppData\Local\Temp\opencode\flyway-baseline\scheduler_service_backup.sql`（6MB） |
| **开发环境 pg15.16（10.6.43.12:31543/scheduler_service，postgres 超级用户）** | 2026-12-01 | 建库 `CREATE DATABASE scheduler_service` + migrate（全新空库，不带 baselineOnMigrate） | `robot_scheduler_flyway_history` 1 行 `1 / init scheduler core / SQL / t`；8 张业务表（t_charger / t_external_activity / t_map_metadata / t_robot_event / t_robot_runtime / t_task_record / t_task_state / t_traffic_event）；无数据 |

## 配置改动

| 文件 | 改动 | 影响 |
|---|---|---|
| **本机连接 → 开发环境（2026-12-01）** | 见下方「本地连接切换」小节 | 本地 / compose 启动默认连开发环境；切回本机 docker 走 `idea` profile |
| boot application.yml | `spring.flyway.enabled: true → false`（删除 locations/baseline-on-migrate） | **服务启动不再执行迁移**，发版必须先跑 flyway 模块再起服务（对齐 RMS 部署模式） |
| persistence 模块 | 删除 `src/main/resources/db/migration/` 下 12 个 SQL（V1~V12，已合并进 flyway 模块） | 类路径不再携带迁移脚本；`baseline-on-migrate` 若残留 true 会因 missing 校验启动失败——已随 enabled:false 一并关闭 |

### 本地连接切换：本机 docker → 开发环境（2026-12-01）

本机日常开发（IDEA 无 profile 直跑 / compose / start-dev.ps1）的 PG、Redis、RMS 全部由本机 docker 切到开发环境。
**已实测结论**：开发 PG 上 `robot_user` 账号认证失败（FATAL: password authentication failed），开发库实际账号为 `postgres`（密码见仓库根 `.env`，文档不入真实值）；开发实例原本**没有** `scheduler_service` 库（实例上只有 robot-management-service / taskflow-management-service 等），已建库并跑 V1。
MinIO 代码尚未接入（`MapStorageProperties` 仅注释预留），本次不涉及。

| 依赖 | 本机 docker（备用，保留） | 开发环境（当前默认） |
|---|---|---|
| PostgreSQL | `127.0.0.1:55432` robot_user | `10.6.43.12:31543` postgres，库 `scheduler_service`（密码见 `.env`；集群内地址 `dev-postgresql.middleware.svc.cluster.local:5432`，本机不可达，仅部署用） |
| Redis | `127.0.0.1:6379` 无密码 | `10.6.43.16:6379` 带密码（见 `.env`；单节点，非哨兵；哨兵 `10.6.43.12~14:26379` 未采用） |
| RMS | `http://127.0.0.1:18083` | `https://sz-robot-admin.zioneer.com/robot-management-service`（客户端在其后拼 `api/v1/robot-management/rmf/**`） |

| 文件 | 改动 |
|---|---|
| boot `application.yml` | `DB_HOST/DB_PORT/DB_USERNAME/DB_PASSWORD`、`REDIS_HOST/REDIS_PASSWORD`、`RMS_BASE_URL` 的**占位符默认值**改为开发环境（环境变量仍可覆盖） |
| boot `application-idea.yml` | **本机 docker 备用副本**，连接值原样保留；头注释标注用途，并显式 `redis.password: ""`（否则会继承主配置的开发密码，本机 redis 报 AUTH 错误） |
| `local-dev/docker-compose.yml` | 环境变量改为开发环境；移除 `extra_hosts: host.docker.internal` |
| `local-dev/docker-compose.local-docker.yml` | 新增，原 compose 的本机 docker 备用副本（RMS 默认仍为开发网关，与原文件一致） |
| `scripts/start-dev.ps1` | 新增，开发环境直跑脚本 |
| `scripts/start-local.ps1` | 保留为本机 docker 备用脚本，头注释标注（注意其账号 scheduler/scheduler 与 idea profile 的 robot_user 不一致，切回时以实际库账号为准） |

**切回本机 docker**（换新电脑 / 本机 docker 就绪后）：IDEA VM 参数 `-Dspring.profiles.active=idea`；compose 用 `docker compose -f local-dev/docker-compose.local-docker.yml up -d --build`；直跑用 `scripts/start-local.ps1`。

**验证方式**（换环境后逐项核对）：

```sql
-- 开发库 flyway 基线：期望 1 行 1 / init scheduler core / SQL / t
SELECT version, description, type, success FROM robot_scheduler_flyway_history ORDER BY installed_rank;
-- 期望 8
SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name LIKE 't_%';
```

```bash
# Redis：期望 PONG（密码从 .env 取：$REDIS_PASSWORD）
redis-cli -h 10.6.43.16 -p 6379 -a "$REDIS_PASSWORD" ping
# RMS：期望 HTTP 200 且 status=0（2026-12-01 实测 dev 上该 fleet 13 台机器人全部 offline，status/inventory 返回 robots=[] 属正常）
curl -s "https://sz-robot-admin.zioneer.com/robot-management-service/api/v1/robot-management/rmf/fleets/RG_20260407_00001/status"
# 服务启动后：期望 UP，日志 HikariPool 连到 10.6.43.12:31543
curl -s http://127.0.0.1:8877/actuator/health
```

⚠️ 开发库为全新空库：无地图存档，服务以「无图模式」启动（日志 WARN「无激活地图存档且未配置地图文件」），需 `POST /api/v1/maps/upload-package` 上传地图或配置 `MAP_METADATA_PATH` 兜底；连接账号 `postgres` 为超级用户，如需最小权限可另建专用账号。

## MQ / Redis

无新增。

## 定时任务

无新增（内核原有 @Scheduled 不变）。

## 发布顺序（1.0）

1. 备份数据库（`pg_dump`）
2. 跑 `robot-scheduler-flyway` 迁移（老库带 `FLYWAY_BASELINE_ON_MIGRATE=true`，新库不带）
3. 准备环境密钥：按 `.env.example` 在部署机准备同名环境变量（本地 `.env` / compose env_file / K8s Secret / systemd EnvironmentFile 任一），**仓库与镜像内不含任何真实值**
4. 启动 robot-scheduler 服务（启动不再自动建表；缺任一环境变量会启动失败并报缺失键名）
5. 核对：`robot_scheduler_flyway_history` 内容 + 业务表行数 + `/api/v1/runtime/fleets/snapshot` 正常
6. 1.0 之后结构变更一律新增 `V2__xxx.sql`，禁止改动已发布的 V1

## 变更记录

- 2026-12-25 dev：**force-release 补第三层——离线机器人强制清空交通占用/驻留（幽灵占用自助清理）**。12-24 晚 31 车压测进行中遭遇断电重启，`t_robot_runtime` 冻结的占用（含驻留障碍 dwell）次日开机全量恢复，其中 23 台为幽灵（无对应机器人在线），其驻留路点/路段按"物理驻留"语义永不清除，新任务必经点被锁死 300s 超时（5 车压测成功率被压到 41%）。缺口：`force-release-robot` 此前只清使用权+停止确认挂起两层，交通占用/驻留在进程内无任何 API 可清（`releaseAll` 明确不动物理驻留），只能重启+手清数据库。修复：`TrafficRegistry.forceReleaseTraffic(robotCode, reason)` 新通路——占用与驻留一并移除并审计（`FORCE_RELEASE_TRAFFIC` 事件），持久化层与停止确认强制降级同落盘纪律（清空行，重启不复活）；`force-release-robot` 对**离线机器人**（镜像无帧或帧超 15s TTL）自动追加该第三步，响应新增 `traffic_released` 键；在线机器人语义不变（物理驻留是真实资源，不清理）。前端机器人管理页强制释放弹窗同步更新三层文案与结果明细。无 DB/MQ 改动；重启服务生效；调度用户经接口/前端按钮即可自助清理幽灵占用，无需重启调度或动库。

- 2026-12-19 dev：**假离线风暴防护——RMS 链路降级与离线声明确认窗**。30 车压测实录：RMS 过载下间歇返回信封错误（HTTP 200 + `{"status":15000,"data":null}`，风暴期实测 8/8 全错），此前查询端点把错误信封当空车队 → 状态帧停更 15s 全员假离线 → `sweepStaleRobots` 保留交通+弃导航 → 300s 交通获取连锁超时，90 分钟终态任务 100% 失败。三层修复：① 查询信封校验（`HttpRobotManagementClient`，status 非 0 且 data 缺失 → `RmsUnavailableException`，走既有的"保持上一帧"路径；裸 data 兼容形态与 status=0 不受影响）；② 车队链路降级宽限（`sweepStaleRobots`：状态轮询连续 5 次无数据且全队帧同时停更 = 链路故障签名而非集体失联，暂缓失联扫册保住在途任务；新增配置 `robot.scheduler.fleet.link-degrade-max-stale-seconds` 默认 600s，超限仍收敛为下线给任务明确终态；单车停更而其他车帧正常不宽限）；③ RMS 声明离线确认窗（`rmsOffline` 帧立即下线不可派，但失联保留/弃导航需持续观测满确认窗；新增配置 `robot.scheduler.fleet.rms-offline-confirm-seconds` 默认 30s——真实停机延迟半分钟收尾，在线判定抖动不再触发任务连锁死亡）。配套减压：状态轮询周期默认 1Hz → 0.5Hz（`state-interval-millis` 默认 2000ms，环境变量 `FLEET_STATE_INTERVAL_MILLIS` 可调回；fixedDelay 语义=上一轮完成后才计时下一轮，RMS 挂起不堵轮询线程；代价=任务回执检测/停稳确认延迟翻倍，吞吐略降；不变式 interval×5 < stale-after 15s 保证宽限先于帧过期触发）。无 DB/MQ/契约改动；重启服务生效；⚠️ RMS 侧 15000 风暴本身需 RMS 团队排查 dev 实例容量（30 车持续状态帧即触发）。
- 2026-12-19 dev：**切图门禁收敛——只有移动中机器人挡切图**。此前四类阻塞（执行任务/排队任务/外部作业/停止确认挂起）收敛为两类：① 执行中移动任务（持有路线租约）仍阻塞——不能把图从正在动的机器人下面切走；② 停止确认挂起仍阻塞（物理安全），自动降级/force-release 兜底不变。**排队/无租约任务不再挡切图**：激活门禁通过后批量终止，终态 `canceled`、message="地图已切换到 {map} {version}，旧地图排队任务取消"（`TaskExecutionEngine.cancelQueuedTasksForMapSwitch`，只动 QUEUED 相位，未获租约未下发运动指令，机器人 0 损失；激活与准入同监视器串行不误杀并发新任务）。**外部作业（质检/充电等上层业务）不再挡切图**：外业机器人不导航原地驻留，与空闲驻留等价；⚠️ 运维约定：切图后旧图 waypoint ID 对新任务失效，上层应用上报外业结果用自己请求上下文中的原点位，不得再下发旧图点位移动。排空循环同步收敛（只等交通占用，不再等外业——修复"仅有排队任务时排空干等 5 分钟"）。同步 /upload（-package）与异步 /switch-request 行为一致（取消逻辑挂共享激活流程）。409 文案带阻塞机器人明细（配合上一条变更）。无 DB/MQ 改动；重启服务生效。
- 2026-12-19 dev：**运维逃生门统一 + 切图 409/排空明细带阻塞机器人**。① force-release-robot 通路统一：此前只释放使用权、不清停止确认挂起（失联/残留挂起要等最长 10 分钟超时降级），现在一次强制清两样（响应新增 `stop_hold_released` 键，`TrafficRegistry.forceReleaseStopHold` 与超时降级同落盘纪律，重启不复活）；有活动任务仍 409 先 stop。② 同步切图 409 文案带阻塞明细：门禁从布尔改机器人清单（外部作业 + 任务租约 + 停止确认挂起，驻留不算），409 文案列出阻塞机器人（超 20 台截断计数）；异步排空超时的 blocking_robots 同步改用同判据清单（原 occupationSnapshot 含驻留会虚报）。无 DB/MQ 改动；重启服务生效；旧调用方不受影响（响应/文案均为增量信息）。
- 2026-12-19 dev：**敏感配置出库（.env 方案落地）**——仓库不再携带任何环境真实值（地址/账号密码）。`application.yml` 的 DB/Redis/RMS/MinIO 连接默认值改裸占位符（`${DB_PASSWORD}` 等，缺变量启动即失败并报缺失键名），新增 `spring.config.import=optional:file:./.env[.properties]`（IDEA / `java -jar` 直跑自动加载仓库根 `.env`；boot 模块为工作目录时向上找一级）。新增 `.env`（gitignore，唯一密钥源）与 `.env.example`（模板入库，含生产注入说明）；`local-dev/docker-compose*.yml` 改 `env_file: ../.env` 并删除字面密钥；`scripts/start-dev.ps1` / `start-local.ps1` 删除全部密钥导出；`application-idea.yml` 账号密码改占位（切本机 docker 时在 `.env` 填本机值）。**换环境=只改 `.env` 或注入同名环境变量，代码零改动**；生产/K8s 用 Secret 注入即可。历史 commit 中的旧开发环境值不清洗（内网低敏感，用户决策保留）；若仓库将来转公开，先轮换开发环境密钥即可使历史泄露失效。
- 2026-12-14 dev：**失联停止确认加速降级（offline 感知）**——2026-12-14 实录：仿真机 VM 反复掉线（一天 3 次），每次掉线挂起的 stopHolds 都重置 10 分钟降级时钟，切图窗口反复被 409 挡住；离线机器人永远等不到静止确认帧，等满 10 分钟没有意义。`StopHoldDegradeScheduler` 新增离线判定（`FleetStateMirror` 状态帧 15s TTL；镜像中查无此机器人视为离线），离线挂起适用独立短阈值 `robot.scheduler.map.stop-hold-offline-degrade-millis`（默认 120s，环境变量 `MAP_STOP_HOLD_OFFLINE_DEGRADE_MILLIS`）；在线挂起仍用完整 `stop-hold-degrade-millis`（慢确认/重发中不误伤）。降级审计区分「失联加速降级」与「停止确认超时降级」。切图排空路径（60s 均一阈值）行为不变。无 DB/MQ/契约改动；重启服务生效。
- 2026-12-02 dev：**异步切图（层次 2）+ 失联停止确认超时降级落地**——切图从"同步 409 打脸"升级为"一键受理、后台排空、自动落地"。新端点 `POST /api/v1/maps/switch-request`（multipart package，**202 Accepted** + switch_id）与 `GET /api/v1/maps/switch-request/{id}`（phase: pending/draining/switching/done/failed；failed 携带 message 与 blocking_robots 阻塞明细）；后台编排：等门禁收口 → 激活 → done；排空超时（`switch-drain-timeout-seconds`，默认 300s，MAP_SWITCH_DRAIN_TIMEOUT）failed 带明细。**失联防御根治**：stopHolds 挂起超时（`stop-hold-degrade-millis`，默认 10 分钟，MAP_STOP_HOLD_DEGRADE_MILLIS）自动降级——释放冻结预约、保留驻留障碍、不再挡切图（四种触发实录的根治：失联/地图不一致/进程被杀/重启残留）；`StopHoldDegradeScheduler`（30s 周期）+ 切图排空期主动降级（60s 阈值加速收口）；降级落库（重启不复活）。无 DB/MQ 改动；前端可切到异步端点获得进度条体验（旧同步端点保留兼容）。
- 2026-12-02 dev：**地图附件对象存储（MinIO）落地**（商用标配三件套之一，用户架构决策）。新附件写入 MinIO（key=`{mapName}/{version}/{fileName}`，平铺目录时代无法辨认归属的痛点修复），句柄（`minio://bucket/key`）存 t_map_metadata 的 pgm_path/yaml_path 字段（**无 DDL 变化**）；读取双兼容——存量存档的本地路径句柄照常读（Composite 按 supports 分发），配置 `attachment-store: local` 可整体切回本地目录。新增配置 `robot.scheduler.map.attachment-store`（minio|local，默认 minio）+ minio-endpoint/access-key/secret-key/bucket（环境变量 MAP_ATTACHMENT_STORE / MAP_MINIO_* 覆盖）；新增依赖 io.minio:minio:8.5.12（persistence 模块）。**发布依赖：部署环境需可达的 MinIO/对象存储端点**（开发环境 ceph-rgw 现成）；无 MinIO 时设 MAP_ATTACHMENT_STORE=local 兜底。附件本地实现同步升级 key 结构（{map}/{version}/ 子目录）+ 原子写。
- 2026-12-02 dev：交管批次收官（8 commit）：滚动窗口 K=2（openTCS 语义）+ 目标临近锁（提前锁为 full-route 思维残留，30 车实测 42/100 空等超时，已删）+ 死锁解环（victim 入度优先 + 90s 冷却）+ 原子水位门（max-concurrent-windows，check-and-acquire 单临界区）+ 停止确认重发异步化 + DB 连接池 30 预热。容量指标受开发环境 DB 连接质量制约（池 total=0、PG 主动断连），交管逻辑各组件单独验证通过，容量复测待生产独享 PG。
- 2026-12-01 dev：**本机连接切换到开发环境**——`application.yml` 占位符默认值 PG `10.6.43.12:31543`（postgres/postgres）、Redis `10.6.43.16:6379`、RMS `https://sz-robot-admin.zioneer.com/robot-management-service`；开发 PG 新建 `scheduler_service` 库并执行 flyway V1（全新空库）；本机 docker 旧连接保留在 `application-idea.yml` / `docker-compose.local-docker.yml` / `start-local.ps1` 备用；新增 `scripts/start-dev.ps1`。重启服务生效；详见「配置改动 → 本地连接切换」。
- 2026-12-01 dev：**交管滚动窗口模型（B 线）落地**，新增配置 `robot.scheduler.traffic.allocation-mode`（默认 `full-route` 保持 0.5.0 基线行为零变化；`rolling-window` 为 openTCS 思想对比模型：初始只锁前方 K 段窗口 + 目标点，段边界扩租，扩租超时自动绕行重规划，双向车道按活动路线做对向入场预防）+ `window-segments`（默认 2）、`extend-wait-seconds`（默认 90）；可用环境变量 `TRAFFIC_ALLOCATION_MODE` / `TRAFFIC_WINDOW_SEGMENTS` / `TRAFFIC_EXTEND_WAIT_SECONDS` 覆盖。无 DB/MQ/契约改动；重启服务生效；切换 rolling-window 后观测日志出现"窗口扩租等待/扩租超时改道"为预期行为。
- 2026-11-27 dev：RMS 客户端技术栈 RestClient → **Retrofit 2.11.0 + OkHttp 4.12.0 + converter-jackson**（请求/响应全部业务 bean；8 端点契约、三态映射、日志格式、超时语义均不变；rms-client 模块移除 spring-web 依赖）。无发布动作（纯代码内部实现替换），新增三方依赖经公司镜像拉取验证可用。
- 2026-11-27 dev：服务端口统一改为 **8877**（application.yml 默认值 + compose 端口映射/Dockerfile EXPOSE + 全部联调脚本 + 前端 vite 代理 + api-guide）。⚠️ 网关/K8s Service/Ingress 若引用旧端口（8090/8091）需运维同步修改；重启服务与前端 dev server 生效。
- 2026-11-27 dev：引入 robot-scheduler-flyway 模块（flyway 10.10.0），12 个开发迁移合并为 V1 基线；服务关闭启动迁移；本地 dev 库已完成 baseline（数据零改动）。
- 2026-11-27 dev：新增地图包整包直传端点 **`POST /api/v1/maps/upload-package`**（multipart `package` 字段收编辑器导出 zip，服务端解包识别 map_info.json/png/yaml 并激活切图；识别逻辑收归后端，upload-map.ps1 同步简化为直传）；`application.yml` 新增 multipart 上限（默认 64MB，可用 `MAP_UPLOAD_MAX_FILE_SIZE` / `MAP_UPLOAD_MAX_REQUEST_SIZE` 覆盖，含机器人侧 native 包的整包可达 18MB+，Spring 默认 1MB 会拒）。无 DB/MQ 改动；重启服务生效。
- 2026-11-27 dev：**切图后重启自愈修复（17:25 切图致启动变砖事故）**。根因两处叠加：① 启动恢复加载误触发切图清理回调——把刚从 DB 恢复的旧图驻留清出内存，且此时 activeSnapshot 为 null 落库被跳过；② 清理落库依赖当前激活地图。后果：DB 残留旧图驻留行，切图激活新图后重启 → 恢复占用（旧图）与存档（新图）版本不符 → 拒绝启动。修复：启动加载不再触发切图清理（仅真实切图触发）；清理落库不再依赖 activeSnapshot；启动时版本不符改为 **WARN + 丢弃旧占用（内存+落库清理）并继续启动**（在线机器人会随位置帧重新登记驻留），不再拒绝启动——现有 31 行 map1120GTR 残留驻留在下次重启时自动清理，无需手工修 DB。附带修复：切图门禁放宽（静止驻留不再阻塞切图，任务预约/停止确认仍阻塞）；同名同 version 重传地图刷新 activated_at（保证"最后激活的图重启后一定被加载"）。行为变化：启动日志出现"丢弃旧图占用"WARN 属预期自愈，无 DB/MQ 改动。
