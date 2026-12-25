# RMS 接口问题确认清单（调度侧压测实录）

> 目的：2026-12-19 晚 30 机器人压测出现全队任务失败，调度服务已定位自身放大器并修复，但**根因在 RMS 服务/网关侧**。本文档整理调度侧观测到的原始现象与证据，请 RMS 同学逐项确认（末节有具体确认问题清单）。
>
> 整理日期：2026-12-24；压测窗口：2026-12-19 21:20 ~ 22:30。

## 一、调度服务调用 RMS 的接口全景

调度服务（robot-scheduler）通过以下接口对接 RMS（base：`https://sz-robot-admin.zioneer.com/robot-management-service`）：

| # | 方法 + 路径 | 频率 | 用途 | 压测中是否异常 |
|---|---|---|---|---|
| 1 | `GET /api/v1/robot-management/rmf/fleets/{fleet}/status` | 2 秒/次（原 1 秒） | **车队状态聚合**：位置/电量/在线状态 + 命令完成回执 | **是，主要问题** |
| 2 | `GET /api/v1/robot-management/rmf/fleets/{fleet}/inventory` | 10 秒/次 | 车队成员清单 | 同窗口疑似同因失败 |
| 3 | `GET /api/v1/robot-management/robots?page_num=1&page_size=200` | ~10 秒/次 | 机器人管理清单（名称/地图/充电标记） | **是**，同样返回 15000 信封 |
| 4 | `POST /api/v1/robot-management/rmf/robots/{code}/navigate` | 派任务时 | 下发导航目标点 | 未见异常 |
| 5 | `POST /api/v1/robot-management/rmf/robots/{code}/stop` | 取消/失联收尾 | 停止导航 | 未见异常 |
| 6 | `POST /api/v1/robot-management/rmf/robots/{code}/start-activity` | 充电时 | 充电动作 | 未见异常 |
| 7 | `POST /api/v1/robot-management/rmf/robots/{code}/pause-task` / `resume-task` | 低频 | 任务控制 | 未见异常 |
| 8 | `POST /api/v1/robot-management/rmf/robots/{code}/completions/{id}/ack` | 收到回执后 | 回执确认（消费信箱） | 未见异常 |

**关键架构事实**：接口 #1 不只承载状态展示——每台机器人的状态帧里嵌了 `completed_commands` 数组（命令完成回执），调度服务靠它判定"导航是否完成"，即**任务结果的唯一来源**。这个接口过载时，状态感知和任务结果同时断供，杀伤面是全部业务。

## 二、问题 1（主要）：fleet status 在持续负载下返回 15000 错误信封风暴

### 现象

30 机器人压测（30 台 mock 以 1Hz 向 zenoh 灌状态帧，RMS 消费落库）开始数分钟后，`GET /fleets/RG_20260407_00001/status` 开始**间歇性、后转为持续性**返回：

- HTTP 状态码 **200**（网络层完全正常）
- 响应体为错误信封：`{"status":15000,"msg":"服务器内部错误","data":null}`（58 字节）

实录样本（curl 直打复现，非调度服务转述）：

```json
{"status":15000,"msg":"服务器内部错误","data":null}
```

时间线特征：压测启动 → 前几分钟正常 → 间歇报错（部分请求成功部分 15000）→ 持续风暴（几乎全 15000）→ 停压后逐渐恢复。这是**累积型过载**的典型形态，不是瞬时抖动。

### 疑点：错误信封可能不是 RMS 应用进程生成的

RMS 应用日志在该时间窗**无任何报错**（RMS 同学已查看确认正常运行）。这与"HTTP 200 + 信封体错误 + 应用日志干净"组合起来，指向错误可能产生在**应用进程之前的层**——网关/ingress 的 upstream timeout、熔断或限流的 canned response，即请求可能根本没有到达 RMS 应用完成处理。

另外接口 #3（管理查询 `/robots`）在同一窗口同样返回 15000 信封——多接口同时故障也符合"进程级/网关级过载"，而非单个接口实现 bug。

### 请 RMS 确认的问题

1. **15000 这个错误码是哪一层定义/返回的？** 是 RMS 应用统一异常处理，还是网关（nginx/ingress/网关服务）的 canned response？请提供 15000 的产出位置。
2. **网关侧日志**：请查 2026-12-19 21:20~22:30 窗口内，`/robot-management-service` 路由的 upstream timeout / 熔断开启 / 限流触发记录。
3. **RMS 进程侧水位**：该窗口内 RMS 的 GC 情况、线程池（尤其 HTTP worker）是否打满、DB 连接池是否耗尽、zenoh 状态帧消费是否积压。若能提供当时线程 dump 更佳。
4. **fleet status 聚合接口的实现方式**：是否每次请求都做全车队 DB 聚合查询（O(N) 查询）？有没有缓存？单次请求的 DB 查询次数/耗时大约多少？
5. **同一请求是否带 `robot_name` 过滤参数时实现路径不同**（调度侧可按单车查询，但需要知道单查是否显著更便宜）。

## 三、问题 2：状态帧里 online_status 秒级乱翻

### 现象

压测风暴期间， fleet status 返回的帧中机器人 `online_status`（RMS 对机器人在线的判定）出现高频翻转：观测窗口内全队离线翻转累计约 3959 次，同一台机器人约 70ms 内 offline→online 横跳。

调度侧推断：RMS 过载时，其在线判定依赖的查询/超时本身不稳定，导致**判定结果随负载抖动**，并非机器人真实离线（mock 进程全程存活）。

### 请 RMS 确认的问题

6. `online_status` 的判定逻辑是什么（心跳超时阈值？依赖 DB 查询？）？过载/查询超时时返回什么值？
7. 是否存在"查询失败按 offline 返回"或"判定结果不缓存、每次实时算"之类的实现，能解释秒级乱翻？

## 四、问题 3：容量水位未知（商用化前必须标定）

30 台机器人 @ 1Hz 状态上报即触发持续错误风暴；10 台规模的历史压测从未触发。目前**不知道 RMS 单实例的容量上限**，商用化部署无法给出车队规模承诺。

### 请 RMS 确认的问题

8. zenoh 状态帧消费 → 落库这条链路的实现（逐条写 DB？批量？有无缓冲队列）？单车 1Hz 时每秒产生多少 DB 写入？
9. fleet status 聚合查询的**单车成本**（一次请求随车队数线性增长的部分有多大）？
10. 能否配合做一次容量标定压测：梯度加车（10/20/30/40/50 台），找出错误率开始爬升的拐点，写进部署文档作为容量基线？

## 五、调度侧已做的缓解（供参考）

以下为调度服务侧已实现的防护（不解决 RMS 过载本身，只保证 RMS 抖动时调度不再连锁崩坏）：

- 2 秒轮询减压（`fixedDelay` 语义：上一轮完成才发下一轮，RMS 挂起不会堆请求）；
- 查询信封校验：HTTP 200 + `status≠0 + data=null` 按服务不可用处理（保持上一帧镜像），不再误判为空车队；
- 车队链路降级宽限：全队帧同时停更 + 连续轮询无数据 → 判定为链路故障，暂缓失联扫册（600 秒上限收敛）；
- RMS 声明离线确认窗：`online_status=offline` 需持续 30 秒才执行资源保留/弃导航，秒级翻转不再触发。

## 五之补、问题 4（2026-12-25 新增）：机器人任务结果转发到 completed_commands 丢失 data 块

### 现象

mock 机器人完成质检动作后在 zenoh 发布 `task/result_report` 事件，信封完整：

```json
{"status": 0, "data": {"task_id": "...", "action_id": "...", "action_type": "...", "action_status": 3,
  "msg": "task success!", "result_report": {...}}, "timestamp": 1798...}
```

（mock 源码 `MockRobotCore.java` `taskResultReportEnvelope`；真机上报契约相同。）

但调度侧从 fleet status 的 `completed_commands[].raw_result` 读到的内容**只剩 `timestamp`，`data` 块为缺失**——外部活动镜像（按真机契约提取 `raw_result.data.action_type/action_status/result_report`）存档后字段全空，上层等待 `action_status=3` 判定完成全部超时误判失败。12-25 五车压测 110 轮中 23 轮质检全部因此误报失败（动作实际已完成，`robot_reported_ms` 时间戳存在）。

### 请 RMS 确认的问题

11. `task/result_report` 事件的消费端在哪？转发到 `completed_commands[].raw_result` 的组装逻辑是什么，为什么 `data` 块没有透传？
12. 真机上报的同名事件是否能正常透传 `data`（真机质检流程 action_status 判定历史上是好的）？mock 的事件形状与真机有无差异（topic 名、信封结构）？

## 六、建议的 RMS 侧优化方向（按收益排序，供讨论）

1. **fleet status 加内存快照**：机器人状态上报/zenoh 消费时顺手更新内存快照，查询直接读快照返回——O(N) DB 聚合变 O(1) 内存读，改动只在查询路径，预计能基本消灭超时；
2. **网关排查与配置**：先实锤问题二的第 1~2 项；若是 upstream timeout，调整该路由超时或加响应缓存；若是限流，给调度服务单独配额；
3. **zenoh 消费削峰**：批量落库/异步缓冲，避免高峰期 DB 写入排队拖垮同进程的查询线程；
4. **（可后置）推送替代轮询**：zenoh 基础设施已有，可增加 RMS→调度的状态推送主题，消除轮询负载——改动较大，商用化多集群阶段再议。
