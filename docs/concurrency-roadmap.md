# 锁与并发开发现状与路线（2026-11-18 分析）

> 定位：单活单实例 + 进程内互斥 + DB 只做恢复（多实例演进见 multi-instance-roadmap.md）。
> 本文档盘点现状家底、列出风险清单，并给出 P0 修复 → 高并发加固 → 多实例演进的三阶段路线。

## 一、总体判断

并发设计并非空白，而是明确选择了"单活单进程互斥"架构且纪律较好（先库后内存、写失败不确认、无长事务）。
开发方向不是"到处补分布式锁"，而是：

1. 修掉单机模式下真实存在的竞态 bug（P0，与部署形态无关）
2. 单活架构下的高并发加固（锁粒度 / 锁内 IO / 过载控制）
3. 按自带 roadmap 分阶段演进多实例（读镜像 → leader 租约 → 正本 Redis 化）

## 二、家底盘点（已做对，不要推倒）

| 能力 | 现状 | 位置 |
|---|---|---|
| 受理幂等 | task_id 幂等重放、payload 变更返 409、多个唯一索引、撞键兜底转更新 | `DefaultSchedulerFacade:919-933`、`MybatisTaskStateRecordRepository:46-49` |
| 回执幂等 | `pendingByRobot.remove(robot, pending)` 原子认领，二次回执自然丢弃；外部回执按 rms_command_id 去重 | `RobotCommandExecutor:110`、`ExternalActivityMirror:80-87` |
| 释放幂等 | stop 幂等契约：NO_ACTIVE_TASK / already failed 归一成功（2026-11-03 真机事故教训） | `HttpRobotManagementClient:305-312` |
| 同机互斥 | registry synchronized + per-robot Semaphore(1) + ReentrantLock + 分配后同步置 running | `TaskAssignmentRegistry:209,224`、`TaskExecutionEngine:105,401` |
| 写入纪律 | 先提交 DB 事务再改内存、写失败 503 不确认、HTTP 全在事务外（无长事务） | `MybatisRobotRuntimeRepository:38-45` |
| 崩溃恢复 | 启动恢复登记、孤儿任务止损、租约 120s 看门狗回收 | `OwnershipWatchdog:34-63`、`TaskExecutionEngine:277-281` |

## 三、风险清单

### P0 —— 单机模式下的真 bug（立即修）

1. **RobotSnapshot 数据竞争**：`FleetStateMirror:18` CHM 存可变 POJO 引用，FleetManager 轮询线程原地 merge 字段（`FleetManager:210,658`），引擎虚拟线程并发读 x/y/mode——无 happens-before，可能读到撕裂/过期值。
   方向：RobotSnapshot 改不可变对象，merge 时构建新实例 put 覆盖（CHM 值替换天然安全）。
2. **全库无乐观锁，UPDATE 无条件按 id**：无 version 列。check-then-act 集中在：`TaskStateMirror.persistAsync`（find→改→update）、`MybatisRobotRuntimeRepository` 全读改写（一致性押在 JVM 锁上）、并发双 stop 双写 cancelRequest（`DefaultSchedulerFacade:255-271`）。
   方向：MyBatis-Plus `@Version` 乐观锁，或 `LambdaUpdateWrapper.eq(status, 旧值)` 状态机条件更新 + 失败重读（纯 MP API，符合 AGENTS.md）。
3. **任务状态事件乱序覆盖**：queued/underway 事件由不同虚拟线程异步发布可能乱序（`TaskExecutionEngine:153-160 vs :250`），旧相位晚到覆盖新相位。
   方向：状态流转加单调守卫——相位只许前进（与 2 同一机制）。

### P1 —— 高并发瓶颈（单活也要面对）

4. **全局锁粒度过粗**：TaskAssignmentRegistry 一把 synchronized 管全部机器人；facade 多个 synchronized 块叠加，30 台高频提交时全局串行。
   方向：按 robotCode 分条锁（先例：`MybatisTaskStateRecordRepository:25` 的 64 分条锁）。
5. **锁内做 HTTP 重试**：RobotCommandExecutor per-robot ReentrantLock 内 HTTP + 3 次退避（最坏持锁几十秒），同机器人命令/回执全堵。
   方向：锁内只做 pending 登记，下发与重试移到锁外（参照 RMS 侧"受理-异步下发-租约"模式）。
6. **无过载控制**：虚拟线程不设限，洪峰 → 无限排队 → DB/RMS 打满（acceptance-and-recovery.md 待完善第 1 项）。
   方向：全局 + 单车积压上限，超限明确拒绝（503 + 可重试语义）。
7. **同步事件落库阻塞执行线程**：SchedulerEventBus 为 Spring 同步事件，落库在发布线程内。
   方向：审计类事件异步/批量；状态关键事件保序同步。

### P2 —— 多实例缺口（当前明确不支持，防误上线多副本）

- 所有正本均进程内存态（TaskAssignmentRegistry 的 6 个 HashMap、PersistentTrafficRegistry、engine.taskStates），第二副本即双主。
- 12 处 @Scheduled 无分布式防重。
- `DbChargerPool:21` 注释称"多实例由 DB+行锁保证"，实际 updateOccupancy 为无条件读改写——注释与实现不符。

## 四、三阶段路线

| 阶段 | 内容 | 验证 |
|---|---|---|
| 0 修竞态 | P0 三项 + 并发回归用例（双提交同 task_id / 并发双 stop / 并发分配同机器人——现有 349 用例缺并发对抗场景） | 新增并发单测全绿 + 全量回归 |
| 1 高并发（仍单活） | 分条锁、锁外重试、有界准入、事件异步化 | 复用 ThirtyRobotWorkflowTest 30 台骨架加洪峰/异常注入；受理 P95 < 1s、状态帧 < 5s（acceptance-and-recovery.md 参考线） |
| 2 高可用（多实例） | 按 multi-instance-roadmap.md 顺序：①快照镜像写 Redis（只读扩展，无一致性风险）→ ②leader 租约单主（参照 qc-robot RedisLeaseLockService：SET NX + Lua 续期/释放；@Scheduled 随 leader 单点执行）→ ③正本 Redis 化（TrafficRegistry SETNX+租约、分配触发 RLock、充电桩 DB 条件更新） | 双实例启动恰好一个 leader；kill 主实例后接管正确 |

与下层 RMS 的对照：RMS 三层防护 = 幂等唯一键 → DB lease/version 乐观锁 + 续期回收 → Redis per-robot 锁。本调度已有第一层八成，第二层缺 version/条件更新，第三层为零——恰好对应阶段 0/1/2。

## 五、并发专项验证清单

- 同 task_id 并发双提交 → 恰好一个受理，另一个重放/409
- 同机器人并发两任务 → 第二个被拒/排队
- 并发 stop + 完成 → 恰好一次终态
- 30 台洪峰 goto-place → 无 5xx 雪崩、P95 达标
- 执行中 kill -9 重启 → 恢复正确、无双导航（现有场景 G）
- （阶段 2 后）双实例同时启动 → 恰好一个 leader
