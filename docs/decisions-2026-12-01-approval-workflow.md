# 决策记录（2026-12-01）：自动命令审批工作流（PR3a）

> 本轮由用户裁定三项决策：**1A 全部需人工确认** / **2A 继续 M9 深水区（PR3/PR4）** /
> **3A PR3a 期间补多机 E2E 证据**。本文件记录裁决、实现边界与重开条件；
> 实现与钉测试同笔提交（PR3a）。

---

## 决策一：自动执行的审批姿态——**全部需人工确认**（1A）

**结论**：自动路径的「危险动作」不再"默认拒绝然后无路可走"，而是**落 PENDING
申请单，人工批准后才执行**；批准/拒绝/执行结果全部写审计哈希链。

**语义**（`AutoCommandGate.decide` 三态）：

| 判定 | 含义 | 调用方 |
|---|---|---|
| `ALLOWED` | 逃生阀 `aerofleet.auto-command.require-approval=false` 显式关闭 | 直接下发 |
| `QUEUED` | 已创建 PENDING 申请单（去重），等待人工批准 | 不得下发，记录 approvalId |
| `DENIED` | 动作无审批执行实现 / 队列满 / 门未接线 | 不得下发 |

**本批纳入审批执行的动作：`ARM_START_MISSION`（无人值守自动起飞）**
- 申请时任务已通过围栏预检的 `uploadMission` 上传；
- 批准后执行 `arm + startMission`（ARM 的围栏预检在 `DroneCommandService` 内生效，不存在绕过）；
- 执行被飞控拒绝/无 ACK → 申请单 `FAILED` + `executionError`，**不假成功**。

**本批不纳入（保持硬拒绝）：自动避障 `DO_REPOSITION`**
- 现有调用点的目标坐标尚未计算（p5/p6 占位 0，`MAV_CMD_DO_REPOSITION` 传 0,0 会被围栏
  当作"无坐标"跳过），且 ArduPilot 需先切 GUIDED；
- 给这类动作建可批准申请单 = 允许执行一条参数不完整的重定位命令，故 `DENIED`；
- **重开条件**：PR3b 补齐"按批准时的实时位置计算目标坐标 + 模式切换 + 围栏复核"后纳入。

**接口**：
- `GET /api/v1/approvals?status=PENDING`（OBSERVER；按租户过滤）
- `GET /api/v1/approvals/{id}`
- `POST /api/v1/approvals/{id}/approve|reject` body `{"reason": "..."}`（OPERATOR）
- 非 PENDING 再次决策 → 409；不可见申请 → 404（不泄露存在性）；非法 status 参数 → 400。

**有界/过期**：TTL `aerofleet.approval.ttl-seconds=300`（后台每 30s 扫过期）、
PENDING 上限 `aerofleet.approval.max-pending=100`（满则新申请 `DENIED`，fail-closed）、
终态申请单保留 `aerofleet.approval.retention-seconds=3600`（超期移出内存，审计哈希链保留历史）。

**已知边界**（诚实记录）：
1. 申请单为**内存态**（重启丢失 PENDING；审计哈希链保留历史）——持久化与多实例共享属后续；
2. 无 WebSocket 推送（操作人经 REST 轮询）；GCS 审批面板属后续；
3. `ARM_START_MISSION` 执行前的"围栏复核"落在 `DroneCommandService.command`（ARM 预检），
   任务内容本身在 upload 时已逐航点预检。

## 决策二：M9 继续深水区（2A）

继续 PR3b（引擎执行端口 + 自动避障重定位的真实坐标/模式切换）与 PR4（持续服务/自愈闭环 +
deployments 投影）。T1 真机验证仍需用户安排硬件（2–3 架 PX4/ArduPilot + 安全飞手 + 场地）。

## 决策三：多机 E2E 证据（3A，已交付）

新增 `scripts/e2e-emergency-orch-engine.ps1` 并**本机实跑通过（19/19 断言）**：

- 环境：cloud-backend（dev profile + `--aerofleet.emergency.orch.engine-enabled=true`）
  + 2 台 drone-sim（sysid=1/2，端口 14546/14547）
- 证据（真实 REST 响应）：
  - 双机 online；
  - `POST /emergency/orch/start` → planId=10001，台账出现 `enginePlanId=1`；
  - 阶段 0/1/2 = COMPLETED、阶段 3 = RUNNING、阶段 4 = PENDING（引擎五阶段真实推进）；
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
| 审批单持久化 / 多实例共享 | 需要集群部署或审计要求升级时 |
| GCS 审批面板 | 无 REST 客户端也想用人确认时（当前 REST 已可用） |
| 放宽为 B（分级）/C（全自动） | 付费客户书面要求 + 合同责任条款明确 + 审计/逃生阀演练通过 |
