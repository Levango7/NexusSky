# 决策记录（2026-12-01）：自动命令审批工作流（PR3a）

> 本轮由用户裁定三项决策：**1A 全部需人工确认** / **2A 继续 M9 深水区（PR3/PR4）** /
> **3A PR3a 期间补多机 E2E 证据**。本文件记录裁决、实现边界与重开条件；
> 实现与钉测试同笔提交（PR3a）。
>
> **设计修订说明**：初版曾让批准接口直接执行 `arm+startMission`。两次独立审查
> （reviewer + security）均判定该路径为 Critical：批准发生在无人值守编排之外，
> 会绕过「开门→上传→起飞→监测→关门」完整生命周期，可能对已在飞行的飞机重启航线、
> 留下解锁飞机与开门机巢。现改为**异步消费语义**：批准只是授权令牌，执行始终发生在
> 编排的完整现场流程内。

---

## 决策一：自动执行的审批姿态——**全部需人工确认**（1A）

**结论**：自动路径的「危险动作」不再"默认拒绝然后无路可走"，而是**落 PENDING
申请单，人工批准后，由自动路径在下一个调度周期按完整生命周期执行**；
申请与决策全程写审计哈希链。

**语义**（`AutoCommandGate.decide` 三态 + 之后的人工批准）：

| 判定 | 含义 | 调用方 |
|---|---|---|
| `ALLOWED`（approvalId=null） | 逃生阀 `aerofleet.auto-command.require-approval=false` 显式关闭 | 直接按完整流程执行 |
| `ALLOWED`（approvalId=N） | 消费了一张人工批准的申请单 | 按完整流程执行；结束时回写尝试结果 |
| `QUEUED` | 已创建/复用 PENDING 申请单，等待人工批准 | **立即结束本次运行**（不开门/不上传/不 arm） |
| `DENIED` | 动作未纳入审批管理 / 队列满 / 门未接线 | 不得下发 |

**执行的完整生命周期**（全部由 `UnattendedScheduler` 拥有）：审批门判定（最前）→
开门 → 等 OPEN → 建巡检任务 → 生成/上传任务（**显式检查 `MissionUploadResult`，
失败即中止**）→ arm → startMission → 监测起飞/落地 → 关门 → run/巡检任务收口。
- 执行成功：消费的申请单 `executed=true`（仍 APPROVED）。
- 执行失败：申请单 `FAILED` + `executionError`——**需重新批准**才能再次自动执行。

**本批纳入审批执行的动作：`ARM_START_MISSION`（无人值守自动起飞）**

**本批不纳入（保持硬拒绝）：自动避障 `DO_REPOSITION`**（PR3b-2 已纳入为
`OBSTACLE_REPOSITION`，见下节）
- 现有调用点的目标坐标尚未计算（p5/p6 占位 0，`MAV_CMD_DO_REPOSITION` 传 0,0 会被围栏
  当作"无坐标"跳过），且 ArduPilot 需先切 GUIDED；
- 给这类动作建可批准申请单 = 允许执行一条参数不完整的重定位命令，故 `DENIED`；
- **重开条件**：PR3b 补齐"按批准时实时位置计算目标坐标 + 模式切换 + 围栏复核"后纳入。

**接口**：
- `GET /api/v1/approvals?status=PENDING`（OBSERVER；按租户过滤，pending 计数同口径）
- `GET /api/v1/approvals/{id}`
- `POST /api/v1/approvals/{id}/approve|reject` body `{"reason": "..."}`（OPERATOR）
  - **身份必须可归属**：JWT subject 或 API Key ID（审计记为 `apikey:<id>`）；
    两者都不可解析 → 401（审批是安全动作，不接受匿名）
  - 非 PENDING 再次决策 → 409；不可见申请 → 404（不泄露存在性）；非法 status → 400
  - 批准**不执行命令**：响应 `status=APPROVED, executed=false`，执行发生在下一调度周期

**有界/过期**：TTL `aerofleet.approval.ttl-seconds=300`（后台每 30s 扫过期；
**批准时锁内复核过期**，扫描间隔内过期单不能批）；PENDING 上限
`aerofleet.approval.max-pending=100`（满则 `DENIED`，fail-closed）；终态保留
`aerofleet.approval.retention-seconds=3600`（超期移出内存，审计链保留历史）；
**批准后消费窗口** `aerofleet.approval.approved-ttl-seconds=604800`（7 天）——
APPROVED 未执行单不被 1h 保留期清掉，超窗未消费才 EXPIRED（长 cron 间隔不会静默失效）。

**去重键**：sysid + action + source + 租户 + **参数快照**（dockId/scheduleId）。
不同 schedule 共用同一 sysid 不会复用旧单——审批所见与实际要执行的任务一致。

**已知边界**（诚实记录）：
1. ~~申请单为**内存态**（重启丢失 PENDING；审计哈希链保留历史）——持久化与多实例共享属后续~~
   **2026-12-05 更新：单实例持久化已交付（V45 `approval_tickets` + 写穿/启动读穿，
   `aerofleet.approval.persist=true`）**；多实例共享/分布式认领租约仍属后续；
2. 执行时机=**下一个调度周期**（cron 间隔决定延迟）；"批准即立即执行"需在 PR3b 加
   "批准触发立即调度"通道；
3. 无 WebSocket 推送与 GCS 审批面板（REST 已可用）；
4. PENDING 上限为全局而非按租户（单租户可占满，其他租户新申请被 DENIED——fail-closed 方向，可接受）。

## 决策二：M9 继续深水区（2A）

继续 PR3b（引擎执行端口 + 自动避障重定位的真实坐标/模式切换）与 PR4（持续服务/自愈闭环 +
deployments 投影）。T1 真机验证仍需用户安排硬件（2–3 架 PX4/ArduPilot + 安全飞手 + 场地）。

## 决策三：多机 E2E 证据（3A，已交付）

新增 `scripts/e2e-emergency-orch-engine.ps1` 并**本机实跑通过（17/17 断言）**：

- 环境：cloud-backend（dev profile + `--aerofleet.emergency.orch.engine-enabled=true`）
  + 2 台 drone-sim（sysid=1/2，端口 14546/14547；脚本开头有端口占用预检）
- 证据（真实 REST 响应）：
  - 双机 online；
  - `POST /emergency/orch/start` → planId，台账出现 `enginePlanId`；
  - 阶段 0/1/2 = COMPLETED、阶段 3 = RUNNING、阶段 4 = PENDING——**阶段 0–2 由
    `startOrchestration` 同步执行，本 E2E 证明的是"执行结果被真实投影到台账"，
    不宣称"异步时序"**；
  - `coverageRate=100`（CoverageOptimizer 用真实机队快照）；`connectRate=0`
    （引擎在无组网集成时写的占位 100% **不投影**，不造 100% 连通假证据）；
  - `coverage` 端点形状（deployments/uncoveredAreas 数组）；
  - `abort` → 计划 ABORTED，阶段 3 被引擎置 ABORTED。
- **口径**：这是"模拟器多机 + 云端引擎接入"的 **T2 级** E2E，不是真机 T1 证据；
  引擎执行链（`FleetCommandSink`）尚未接入，本 E2E **零飞控命令**。

## PR3b-2 交付：审批消费通道 + 自动避障纳入审批（2026-12-02）

**批准即执行（仅分发动作）**：新增 `ApprovedCommandDispatcher`
（`io.aerofleet.cloud.gate`）：

- `ApprovalService.approve` 置 APPROVED 后发布 `ApprovalApprovedEvent`；分发器在
  **HTTP 线程只入队**，由单线程 worker 异步执行（绝不在请求线程发命令）；
- `@Scheduled(fixedDelayString = "${aerofleet.approval.dispatch-interval-ms:2000}")`
  扫描兜底（重启/丢事件/发布失败）；
- `ApprovalService.claimForExecution(id)` 认领租约（默认 30s）保证事件与扫描并发下
  同一单只执行一次；只认领 `isDispatched(action)` 的动作——**永不抢 ARM_START_MISSION**
  （其消费点仍在 UnattendedScheduler，语义未变）；
- 执行前复核 fail-closed：设备租户 == 申请单租户、在线、armed、目标坐标有限性、
  `ensureGuided`、`DO_REPOSITION` 返回 ACCEPTED；失败写 FAILED + executionError，
  **不自动重试**（需重新批准）。

**自动避障纳入审批**：`ObstacleAvoidanceController` 的 WAYPOINT_OFFSET 分支改为
先算目标坐标（机头相对方向 × safetyDistance）、把 `lat/lon/alt` 写入申请单，再经门
（动作名 `OBSTACLE_REPOSITION`）；审批开启时报告循环**只入队、不下发命令**；
逃生阀 `require-approval=false` 时仍在报告内直接执行（原语义）。执行使用申请单里
审批人看到的坐标，不用批准后重算的目标。

**去重/冷却/窗口（分发动作专属）**：
- 同键（sysid+action+source+租户）PENDING 且目标 ≤10m → 复用；>10m → 旧单
  EXPIRED(`superseded`)、按新目标新建；
- APPROVED 未执行 → 复用（**已批准内容不被静默替换**）；
- 结算（执行/拒绝/过期）后 `aerofleet.approval.obstacle-cooldown-seconds=30` 冷却，
  期内新申请被门判 DENIED、不建单；
- 批准后执行窗口 `aerofleet.approval.obstacle-approved-window-seconds=120`（短窗口：
  位置变更基于当时障碍态势，不能用 7 天窗口）；调度周期动作仍用 7 天窗口。

**已知边界（本轮）**：
1. 分发动作执行后不更新 `ObstacleStatus.lastMode`（状态接口不显示"避让中"；
   不影响命令安全，属可观测性后续）；
2. ~~审批单仍为内存态~~ **2026-12-05 更新：单实例重启存活已交付**（V45 写穿/读穿；审计哈希链仍保留历史）；
3. 分发器为单实例内存队列：多实例部署依赖各自扫描 + 同内存态 claim 租约，
   持久化/分布式租约属后续；
4. 真 SITL 未跑：本机 WSL 只有 PX4 SITL（PX4 不支持 ArduPilot 的
   GUIDED/DO_REPOSITION 语义），ArduPilot SITL 未安装 ⇒ 实跑证据用自研
   drone-sim 的 T2 全链路（见下节），不宣称 T1/T2-SITL。

## PR3b-2 实跑证据：`scripts/e2e-approval-dispatch.ps1`（T2）

drone-sim（`--budget standard --obstacle --scenario obstacle:90:300:1.0:0`，
sysid=9）+ cloud-backend（dev + H2 mem + `require-approval=true`）**本机实跑
17/17 断言 PASS**：

- HIGH 障碍 → `PENDING` 申请单（action=`OBSTACLE_REPOSITION`，params 含目标
  lat/lon/alt）；**批准前 sim 零 DO_REPOSITION**（门只入队）；
- `POST /approvals/{id}/approve` → dispatcher 异步执行 → `executed=true`、
  `executionError` 为空；
- **sim 日志出现 `DO_REPOSITION: fly to lat=...`，且经纬度与申请单参数一致**
  （真实 MAVLink COMMAND_INT 往返，sim=22.5906543731689 vs
  approval=22.5906550339197；经度同理）——不是"零命令"假证据；
- 已执行申请单再次 approve → **HTTP 409**（一次性授权不可重放）。

口径：这是"自研模拟器 + 云端审批/分发"的 T2 级 E2E；ArduPilot SITL/真机（T1）
仍需 Linux/WSL 安装 ArduPilot 或用户安排实机。

## PR3b-3 交付：引擎执行端口 + 编队保持过门（2026-12-02）

**引擎执行端口**（`orchestration-core` 新增 `FleetCommandSink` 端口）：
- 引擎阶段 2（组网部署）按 `DeploymentPlan` 逐机请求 `reposition(droneId, lat, lon,
  alt, missionRef)`，`missionRef=orch-plan:<id>` 进审批申请单溯源；null sink 时保持
  迁移前行为（只记录台账）。
- 单机拒绝/异常只记台账（`FleetDeployment requested/accepted`），**不让阶段失败**。

**云端实现 `CloudFleetCommandSink`**（用户决策 1A）：
- **仅空中机**：离线/未解锁/在地面（`relativeAlt≤0`）的成员拒绝部署请求；
- **逐机审批**：动作名 `FLEET_REPOSITION` 经 `AutoCommandGate` 入队，人工批准后由
  `ApprovedCommandDispatcher` 异步执行（与避障共用分发通道与
  `RepositionExecutor` 的 fail-closed 复核）；逃生阀 `require-approval=false` 时直接下发；
- **载荷仅记录**：cell/relay/txPower 只写日志台账，绝不产生飞控命令。

**执行前复核抽取**：新增 `RepositionExecutor`（租户/在线/armed/目标有限性/
GUIDED/围栏），`ApprovedCommandDispatcher` 与 `CloudFleetCommandSink` 共用，
消除两份执行逻辑。分发动作集合扩展为
`OBSTACLE_REPOSITION / FLEET_REPOSITION / FORMATION_REPOSITION`（仍永不含
`ARM_START_MISSION`）。

**FormationKeeper 过门**：STABLE 状态的偏差修正（FR-08）此前直接下发
`DO_REPOSITION`，绕过审批。现改为动作 `FORMATION_REPOSITION`（params 含
formationId + 目标坐标）过 `AutoCommandGate`：审批开启时只入队（同目标 1Hz
去重为一张申请单），批准后由分发器执行；逃生阀保持原直接下发语义。
**包络授权**（编队创建时一次性批准长期容差修正）作为后续优化，本轮采用严格逐次过门。

**E2E 证据（T2，`scripts/e2e-orch-fleet-deploy.ps1`，本机 15/15 PASS）**：
双 drone-sim 上线/arm/takeoff（仅空中机门槛）→ `POST /emergency/orch/start` →
引擎阶段 2 COMPLETED → 生成 `FLEET_REPOSITION` PENDING（params 含目标 +
missionRef）→ **批准前双 sim 零 DO_REPOSITION** → 逐机批准 → dispatcher
`executed=true` → 对应 sim 收到真实 `COMMAND_INT` 且经纬度与申请单一致 →
重复批准 409 → 后端日志出现 `fleet payload (record-only)`。
**口径**：自研模拟器 T2，不是 PX4/ArduPilot SITL，不是 T1 真机。

**已知边界（本轮）**：
1. abort 计划**不会撤回**已入队的 `FLEET_REPOSITION` 申请单——审批人需按
   `missionRef=orch-plan:<id>` 核对计划状态；申请单与计划生命周期的联动
   （abort→EXPIRED）留给 PR4 自愈闭环；
2. 同一飞机若同时属于多个编队，`FORMATION_REPOSITION` 去重键含 `formationId`
   作用域（不会互相串用）；但逐次审批在持续漂移场景可能产生周期性申请
   （30s 冷却），包络授权属后续优化；
3. ~~审批单仍为内存态~~ **2026-12-05 更新：单实例重启存活已交付**（V45 写穿/读穿；审计链保留历史）。

## PR4 交付：持续服务自愈闭环 + 在线率/部署方案投影（2026-12-02）

**引擎自愈（orchestration-core）**：
- `onDroneLost` 在 CONTINUOUS_SERVICE 期间：phase3 完成 → phase4 执行；
- `doSelfHealing` 用 `FleetStateProvider` 快照重跑覆盖优化，经 `DynamicReconfigurator`
  决策：MESH_SELF_HEAL（覆盖下降 < 阈值）仅记录；FULL_REPLAN（≥ 阈值）更新部署方案
  并经 `FleetCommandSink` 逐机请求（审批后由分发器执行）；
- **配置修正**：`coverageDeclineReplanThreshold` 生产值 `10.0` → `0.10`（比例字段；
  自愈此前未接线所以未暴露）。

**宿主（EmergencyOrchEngineService）**：
- tick 检测「曾经在线→现在离线」的计划成员（seenOnline/lostNotified，每 plan+sysid
  一次）→ `onDroneLost`；tick 线程显式绑定 `PLAN_TENANT`（防跨租户机队混入重规划）；
- **connectRate 投影** = 实时**机队在线率**观测（plan 成员 online 比例），不是引擎
  占位 100%，也不是 mesh 拓扑连通率（字段语义在此写明）；
- **engineDeployments 投影**：目标点/基站/中继/txPower/预期覆盖/电量预算；
- **abort 联动**：计划中止时撤回该 `missionRef` 作用域内仍 PENDING 的申请单
  （APPROVED/终态不动），不留「批了就会部署」的死单。

**E2E 证据（T2，`scripts/e2e-orch-self-heal.ps1`，本机 20/20 PASS）**：
双 sim 上线/arm/takeoff → orch start(radius=8000) → 初始 2 张 FLEET_REPOSITION
批准执行 → 杀 sim2 → 心跳超时（10s 阈值）→ 宿主自愈：phase=4/COMPLETED、
connectRate=50、engineDeployments=1 → 新 FLEET_REPOSITION（幸存机）批准 →
sim1 收到第 2 次真实 DO_REPOSITION → 重放 409。
**口径**：自研模拟器 T2，不是 PX4/ArduPilot SITL，不是 T1 真机。

**已知边界（本轮）**：
1. connectRate 语义是「机队在线率」（心跳/online 观测），不是 mesh 拓扑连通率；
2. 自愈只支持丢机触发的 FULL_REPLAN/MESH_SELF_HEAL；低电量轮换/地形变化的
   PARTIAL_REPLAN 仍未接线（DynamicReconfigurator 已有决策 API）；
3. ~~审批单仍为内存态~~ **2026-12-05 更新：单实例重启存活已交付**（V45 写穿/读穿；审计链保留历史）。

## 重开条件汇总

| 事项 | 重开条件 |
|---|---|
| 自动避障重定位可审批 | ✅ 已交付（PR3b-2）：申请单携带目标坐标，GUIDED/围栏在分发器执行前复核 |
| 批准后立即执行 | ✅ 分发动作已交付（事件 + 扫描）；ARM_START_MISSION 仍按下一调度周期执行 |
| 引擎部署执行链 | ✅ 已交付（PR3b-3）：仅空中机、逐机审批、载荷仅记录 |
| 持续服务自愈闭环 | ✅ 已交付（PR4）：丢机→phase4 重规划→审批→幸存机重部署；connectRate/部署投影 |
| 计划中止撤回待批申请 | ✅ 已交付（PR4）：abort 撤回同 missionRef 的 PENDING 申请单 |
| 低电量轮换 / 地形变化重规划 | 需要轮换/重测绘执行链时（DynamicReconfigurator 决策 API 已有，执行属后续） |
| FormationKeeper 包络授权 | 逐次审批体验负担明显时：编队创建一次批准 + 容差/时效包络（需持久化支持） |
| 审批单持久化 / 多实例共享 | 需要集群部署或审计要求升级时 |
| GCS 审批面板 | 无 REST 客户端也想用人确认时（当前 REST 已可用） |
| 放宽为 B（分级）/C（全自动） | 付费客户书面要求 + 合同责任条款明确 + 审计/逃生阀演练通过 |
