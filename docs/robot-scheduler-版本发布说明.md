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

## 配置改动

| 文件 | 改动 | 影响 |
|---|---|---|
| boot application.yml | `spring.flyway.enabled: true → false`（删除 locations/baseline-on-migrate） | **服务启动不再执行迁移**，发版必须先跑 flyway 模块再起服务（对齐 RMS 部署模式） |
| persistence 模块 | 删除 `src/main/resources/db/migration/` 下 12 个 SQL（V1~V12，已合并进 flyway 模块） | 类路径不再携带迁移脚本；`baseline-on-migrate` 若残留 true 会因 missing 校验启动失败——已随 enabled:false 一并关闭 |

## MQ / Redis

无新增。

## 定时任务

无新增（内核原有 @Scheduled 不变）。

## 发布顺序（1.0）

1. 备份数据库（`pg_dump`）
2. 跑 `robot-scheduler-flyway` 迁移（老库带 `FLYWAY_BASELINE_ON_MIGRATE=true`，新库不带）
3. 启动 robot-scheduler 服务（启动不再自动建表）
4. 核对：`robot_scheduler_flyway_history` 内容 + 业务表行数 + `/api/v1/runtime/fleets/snapshot` 正常
5. 1.0 之后结构变更一律新增 `V2__xxx.sql`，禁止改动已发布的 V1

## 变更记录

- 2026-11-27 dev：RMS 客户端技术栈 RestClient → **Retrofit 2.11.0 + OkHttp 4.12.0 + converter-jackson**（请求/响应全部业务 bean；8 端点契约、三态映射、日志格式、超时语义均不变；rms-client 模块移除 spring-web 依赖）。无发布动作（纯代码内部实现替换），新增三方依赖经公司镜像拉取验证可用。
- 2026-11-27 dev：服务端口统一改为 **8877**（application.yml 默认值 + compose 端口映射/Dockerfile EXPOSE + 全部联调脚本 + 前端 vite 代理 + api-guide）。⚠️ 网关/K8s Service/Ingress 若引用旧端口（8090/8091）需运维同步修改；重启服务与前端 dev server 生效。
- 2026-11-27 dev：引入 robot-scheduler-flyway 模块（flyway 10.10.0），12 个开发迁移合并为 V1 基线；服务关闭启动迁移；本地 dev 库已完成 baseline（数据零改动）。
