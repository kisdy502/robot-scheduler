# robot-scheduler-core 核心类导读

> 面向维护者的调度内核地图。行号为源码当前行号，会随提交漂移，按方法名检索为准。

## 0. 一条任务的完整生命周期（主线）

```
上层 POST goto-place
 └─ DefaultSchedulerFacade.gotoPlace (L196)
     ├─ createDispatchRecord (L892)：锁内幂等校验 → t_task_record(published)
     └─ TaskExecutionEngine.submit → taskStates[QUEUED]（虚拟线程异步执行）
         ├─ 自动分配？→ CostBasedTaskAssigner 评分选机器人（无 robot_code 时）
         ├─ waitForRobotReady (L1029)：轮询 FleetStateMirror + Availability + AssignmentRegistry
         ├─ MapManager.bindTask (L68)：绑定地图世代（任务全程锁图）
         ├─ graph.attach 吸附起点 → NavigationGraph.planFromStarts 多起点 Dijkstra
         ├─ InMemoryTrafficRegistry.tryAcquire (L84)：整条路线 段+点 全有或全无
         ├─ ActiveRouteRegistry.register（前端画线）
         └─ navigateBySegments 分段循环 (L667)：
             每段：段前复检 → RobotCommandExecutor.submitNavigation（RMS）
                   → 状态帧回执 complete Future → releaseBehind/releaseSegments（渐进放行）
                   → routeRegistry.advance → "导航进度 i/n" 事件
             末段：confirmArrivalDeviation 到点信任回执（纯观测，11 次×1s 采样）
         └─ finally：到达→releaseAllAndDwell（原子释放+驻留登记）；失败→retainAndStop
 └─ 终态事件 → SchedulerEventBus → TaskStateMirror（rank 防乱序落库）
                              → Facade.onTaskStateEvent（回填 rmf_task_id）
 └─ RecordGcJob 兜底：30min 无内核信号→abandoned；2h→归档
```

## 1. 分域速查表

| 域 | 核心类 | 行数 | 一句话职责 |
|---|---|---|---|
| dispatch | DefaultSchedulerFacade | 1282 | api 层唯一入口：受理/幂等/状态判定链/快照聚合 |
| task | **TaskExecutionEngine** | 1732 | 执行内核：排队→交通租约→分段导航→终态 |
| task | TaskStateMirror | 162 | 任务状态镜像 + rank 防乱序 + 异步落库 |
| traffic | **InMemoryTrafficRegistry** | 326 | 段+点两级集中占用正本（单锁原子） |
| traffic | PersistentTrafficRegistry | 142 | WAL 装饰器：落库成功才算数，失败回滚，结果不明→冻结 |
| traffic | WaitIntentRegistry/DeadlockMonitor | 69/50 | 等待意图登记 + 5s 强连通检测（只告警不让行） |
| traffic | ActiveRouteRegistry | 83 | 路线可视化快照（progress 单调前进） |
| routing | **NavigationGraph** | 431 | 楼层规划图（不可变）+ Dijkstra 时间最优 + 贝塞尔弧长 |
| fleet | **FleetManager** | 744 | RMS 轮询→快照推导（mode/可派/驻留/充电桩释放） |
| fleet | TaskAssignmentRegistry | 339 | taskflow→robot 使用权 + persist-before-confirm |
| fleet | RobotCommandExecutor | 330 | 命令唯一出口（每机串行+重试）+ 回执三级匹配 |
| fleet | RobotEventMonitor | 291 | K8s Events 风格审计事件（翻转去重+节流聚合） |
| assign | CostBasedTaskAssigner | 199 | 总代价=ETA+低电惩罚+忙碌惩罚 |
| charger | LowBatteryChargeSupervisor | 182 | 30s 扫描 idle+电量≤20% 自动返充 |
| map | MapManager | 198 | 地图激活/世代绑定；接纳与激活同监视器串行 |

## 2. 执行内核 TaskExecutionEngine

**状态机**：`ExecutionPhase {QUEUED, RUNNING}` + `markRunning()` synchronized 相位只进不退（L1717）；对外事件 queued→underway→completed/failed/canceled。

**关键常量**：交通重试 3 次/2s、等待上限 300s、到位容差 0.2m（WARN 0.3m、漂移嫌疑 3.0m）、回执确认 11×1s、动作超时 300s。

**取消双路径**（cancel L283）：
- 排队中：`cancelFromQueue()` 原子判定仍 QUEUED → 发布 **canceled**（fork 语义）
- 执行中：`markCanceled` + `retainAndStop`（冻结占用+stop+禁派）→ 发布 **completed + cancellation 标记**
- 重启孤儿（state==null 且无 retire 记录）：`cancelOrphan` 发 stop 止损 + completed+cancellation
- 已终态：`retiredTerminalTasks` 幂等返回

**分段循环**（navigateBySegments L667）：段超时=段长/min(0.2m/s 保守速度,段限速)+60s；`awaitSegmentEntryClear`（L1197）发车前复核下段被占→原地等（8s 事件/300s 超时）+ 登记 waitIntent；`navigationInFlight` 标志决定失败时是 retainAndStop 还是 releaseAll。

**底盘反馈链**（非回调直连）：RMS 状态帧→FleetManager→`RobotCommandExecutor.onCompletedCommands`（L95）按 `sched:robot:seq` uid → cmd_id → last_completed_request 三级匹配，**仅终态回执**（SUCCESS: COMPLETED/SUCCESS/SUCCEEDED；FAILED: FAILED/REJECTED/TIMEOUT/CANCELED/ABORTED/KILLED）才 complete Future。

**并发**：每机 Semaphore(1) 同机串行 + `newVirtualThreadPerTaskExecutor` + KernelTaskState 内 volatile 字段。

## 3. 交通管制 InMemoryTrafficRegistry + 持久化装饰器

**数据**：`occupationByRobot`（正向）+ `segmentOwner/waypointOwner`（反向索引）+ 驻留表 + `stopHolds`。段 ID 契约 `PATH_x#{minId}-{maxId}` **双向统一**（对向互斥防单线对撞）。

**acquire 判定**（tryAcquire L84，单 synchronized）：① awaitingStop 的车拒绝 ② 逐段查正向索引+驻留段 ③ 逐点同查 ④ 全过→merge 并集。**整条路线一次性全有或全无，无两段式 confirm**。

**停止确认三段流**：`retainUntilStopped`（冻结，putIfAbsent）→ `markStopAccepted` → `confirmStopped`（同锁内先转物理驻留再释放，其他车拿不到空档）。

**PersistentTrafficRegistry（WAL 语义）**：before 快照→变更→after 快照→落库成功才确认；失败 `restoreState` 回滚；**结果不明→冻结 before∪candidate 并集**（宁过阻断不放车）。启动恢复不信任上进程 stopAccepted，重新采集位置帧。

**防死锁**：acquire 失败→WaitIntentRegistry 登记（TTL 120s）→ DeadlockMonitor 5s 用**实时**占用快照重算阻塞关系→JGraphT Kosaraju 强连通分量→size>1 即死锁组，**只告警人工介入，不自动让行**。

**驻留防御**：多车同点驻留不拒绝登记（对交通系统隐形更危险），双方保留+`DWELL_CONFLICT` 审计。

## 4. 路径规划 NavigationGraph

- **不可变图**：楼层→jgrapht 加权有向图；边=path 相邻点对展开；**forbidden 区域（maxSpeed≤0）段不建边**；段限速=min(path.maxSpeed, 相交区域限速)；静态边权=length/speed
- **单向路径**：json `isBidirectional=false` → **反向边不建**（有向图不可达，等价 ∞ 权重且无溢出风险）；测试 `plan_unidirectionalPath_onlyOneDirection`
- **CURVE 段弧长**：2 控制点三次贝塞尔 16 段折线采样积分（bezierCurveLength L107）
- **plan（L252）**：Dijkstra + `AsWeightedGraph` 权重视图 `length/min(段限速,机器人速度)`——**时间最优**；封锁段/点在搜索前 filterGraph 剔除（保证绕行正确），起终点强制保留
- **多起点 planFromStarts（L368）**：吸附命中点→单起点；命中段→两端点皆候选（代价=到端点距离/段速度），按 approach+ETA 取最小——修复"就近端点反而回头路"。⚠️ 已知缝隙：单向段的段中吸附未排除 from 端点（倒行逆行道），待修
- **attach（L432）**：全局最近 waypoint 阈值内直选→全边垂距最近吸附→none

## 5. 舰队 FleetManager + 协作类

**三个轮询**：状态 1Hz（失败保帧）/清单 10s/stale 扫描 5s（15s TTL 下线但保留交通占用）。

**mode 推导优先级**（deriveMode L571）：bodyCharging→charging > 非充任务→running > 仅充任务→charging > 无任务位移中→running(上位机直发保底) > 静止→idle。

**可派阻断表**（evaluateDispatchableReason L606）：离线 / 停止确认中 / error·unknown·paused·decommissioned / 无任务位移中 / 地图不一致 / 离图。再叠 `RobotAvailabilityService` 使用权维度。

**到点信任闭环**：命令先登记 pending 再下发（防回执先到漏收）；回执三级匹配后 `ackCompletion` 清 RMS 信箱。辅助：`detectFrozenFeed`（坐标比特级 360s 不变且 running→告警链路冻结）。

**停止信任**：下线 `retainUntilStopped`（不把失联当道路腾空）；恢复后 stop→连续 3 帧位移≤5cm→`confirmStopped` 驻留转正。

**充电桩三联动**：`releaseChargerIfDeparted`（离桩>2.0m 物理释放）/`syncChargerPoolFromDwell`（停在 charge 点补占用）/`releaseChargersOfOfflineRobots`（仅清未知残留）。

**TaskAssignmentRegistry**：同 taskflow 重复 assign 同机=幂等续约，异机 409；**persist-before-confirm**（落库失败 503 让上层原样重试）；`retryFinishingTasks` 5s 收口。

**OwnershipWatchdog**：租约心跳 120s 超时 + 无活动任务 → 孤儿回收（FORCE/ORPHAN_RELEASED 审计）。

## 6. 门面 DefaultSchedulerFacade

- **20+ 端点**：goto-place（统一入口）/dispatch_task（废弃兼容+类型约束 fail-fast：质检=workstation、充电=charge）/stop-task/assign/release/start·finish-operation/task-status/robot-status/chargers/scene-resources/runtime-snapshot/pre-switch-check…
- **幂等**：① dispatch——`idempotent=true` 时同 business_task_id 同 payload 重放、异 payload 409（默认关）② stop——`requestCancel` 条件更新 CAS，并发只有一个胜出 ③ assign/release——taskflow 语义天然幂等
- **状态判定链**（buildStatusResponse L1164）：镜像终态 → cancel_requested → 回执超时 failed → queued；abandoned 呈现 failed；message 优先取内核实时消息
- **buildGoal（L992）**：2026-11 基线纯移动——action 恒 null，charge 目标不可解析时自动选桩

## 7. 分配与充电

- **CostBasedTaskAssigner**：`total = eta + batteryPenalty + busyPenalty`；电量≥30% 无罚、未知保守轻罚、<10% 叠加二次惩罚；charging +120s；running 出局。评分明细随事件 `assignment_trace` 透明化
- **ChargingInterruptionPolicy**：`battery - drain(eta) ≥ 30% + 10pp` 才可中断充电（近任务易放行，远任务门槛自动抬高）
- **LowBatteryChargeSupervisor**：30s 扫 `idle && battery≤20%` → `runIfAllocatable`（与使用权串行）→ 分桩（兜底地图第一个 charge 点）→ submit（requestId=`retreat-{robot}-{ts}`）

## 8. 地图 MapManager

- 激活七步门禁（activate L139）：bindings>0→409 → 恢复地图版本核对 → 交通占用检查（含驻留）→ 构图（失败旧快照不动）→ 清运行态 → upsert 存档 → 发布 snapshot（generation 递增）
- **仅 published 可激活**；任务接纳与激活在同一监视器串行（排队任务也锁图）
- Parser 用**独立 camelCase ObjectMapper**（防 Spring snake_case 全局污染解析为空）

## 9. 看门狗/兜底一览

| 机制 | 周期 | 作用 |
|---|---|---|
| RecordGcJob | 60s | 30min 无内核信号→abandoned；2h→归档 |
| DeadlockMonitor | 5s | 强连通死锁组告警 |
| OwnershipWatchdog | 30s | 使用权租约 120s 孤儿回收 |
| sweepStaleRobots | 5s | 15s 无帧下线（保留占用） |
| retryFinishingTasks | 5s | finish 落库失败重试 |
| TaskStateMirror.isStale | 查询时 | 非终态 >10s 未更新→stale 解析 |

## 10. 常用验证命令

```
mvn -q -pl robot-scheduler-core -am test                              # core 全量测试
mvn -q -pl robot-scheduler-core -am test "-Dtest=NavigationGraphTest" # 单类
mvn -q -DskipTests compile                                            # 全量编译
```
