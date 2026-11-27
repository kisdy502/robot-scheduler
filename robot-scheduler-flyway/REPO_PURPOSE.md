# robot-scheduler-flyway 模块说明

## 模块定位

`robot-scheduler-flyway` 是 `robot-scheduler` 的数据库迁移模块（对齐 `robot-management-flyway` 模式），
职责单一：管理 PG 数据库结构与数据脚本。不提供业务接口、不含 Controller/Service。

构建与执行均独立于主工程（无 parent POM）：

```
mvn -f robot-scheduler-flyway/pom.xml flyway:migrate -Dflyway.url=... -Dflyway.user=... -Dflyway.password=...
```

服务本体（robot-scheduler-boot）**不再启动时跑 Flyway**，迁移作为独立发布步骤执行（先跑本模块，再起服务）。

## history 表

使用独立表 `robot_scheduler_flyway_history`（不与任何旧 history 表冲突）。
服务开发期曾用 Spring Boot 默认 `flyway_schema_history`（V1~V12），该表在老库中**原样保留**仅作历史记录，不再读写。

## 版本基线（1.0）

`V1__init_scheduler_core.sql` = 开发阶段 12 个迁移脚本（V1~V12）合并后的**最终表结构**：

- 中途增删的字段直接进入最终结构（t_task_state.robot_code/business_task_id、t_robot_runtime 租约列等）
- 类型变更沉淀（t_charger.compatible_fleets TEXT[]→text、t_traffic_event.resource_id→TEXT）
- 废弃表不进基线：t_scene_resource_bundle / t_robot_home / t_point（代码已无引用；老库中如有则原样保留，不 DROP）

包含 8 张表：t_task_record、t_task_state、t_charger、t_map_metadata、t_traffic_event、
t_robot_event、t_robot_runtime、t_external_activity。

## 老库数据保护（重要）

已有数据的库（开发期 V1~V12 已应用）首次执行本模块时**必须带 baselineOnMigrate**：

```
FLYWAY_BASELINE_ON_MIGRATE=true
```

flyway 检测到"非空 schema + 无本模块 history"会自动 baseline@1 → **V1 被跳过**（结构已是最终态），
业务数据零改动；之后的 V2+ 正常增量执行。

全新空库**不要**带 baselineOnMigrate（schema 为空时不会触发 baseline，V1 正常建表）。

## 常用命令

本地 Maven：

```
# 迁移（新库）
mvn -f robot-scheduler-flyway/pom.xml flyway:migrate "-Dflyway.url=jdbc:postgresql://127.0.0.1:5432/scheduler_service" "-Dflyway.user=robot_user" "-Dflyway.password=..."

# 迁移（老库首次，跳过 V1）
mvn -f robot-scheduler-flyway/pom.xml flyway:migrate "-Dflyway.url=..." "-Dflyway.user=..." "-Dflyway.password=..." "-Dflyway.baselineOnMigrate=true"

# 查看/校验
mvn -f robot-scheduler-flyway/pom.xml flyway:info "-Dflyway.url=..." "-Dflyway.user=..." "-Dflyway.password=..."
```

Docker（环境变量驱动，见 run-flyway.sh）：FLYWAY_URL / FLYWAY_USER / FLYWAY_PASSWORD / FLYWAY_BASELINE_ON_MIGRATE / FLYWAY_COMMAND。

## 新增迁移的规范

1.0 之后结构变更一律新增 `V2__xxx.sql`、`V3__xxx.sql`……，禁止改动已发布的 V1。
