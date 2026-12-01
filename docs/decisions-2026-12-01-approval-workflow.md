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

**本批不纳入（保持硬拒绝）：自动避障 `DO_REPOSITION`**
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
1. 申请单为**内存态**（重启丢失 PENDING；审计哈希链保留历史）——持久化与多实例共享属后续；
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

## 重开条件汇总

| 事项 | 重开条件 |
|---|---|
| 自动避障重定位可审批 | 目标坐标按批准时实时位置计算 + ArduPilot GUIDED 切换 + 围栏复核（PR3b） |
| 批准后立即执行 | 需"批准触发立即调度"通道（当前等下一个 cron 周期） |
| 审批单持久化 / 多实例共享 | 需要集群部署或审计要求升级时 |
| GCS 审批面板 | 无 REST 客户端也想用人确认时（当前 REST 已可用） |
| 放宽为 B（分级）/C（全自动） | 付费客户书面要求 + 合同责任条款明确 + 审计/逃生阀演练通过 |
