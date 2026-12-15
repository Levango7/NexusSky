# 遥感设备环境源落地方案（已实现记录）

> 计费计量第 7 刀：遥感设备温湿度 / 风阻维度。
> 状态：**已实现（#412，2026-12-13）**，本文件保留为设计记录。
> 未决项：湿度传感器来源、风阻口径 A/B、Cd/A 默认值仍需产品口径。

## 1. 维度定义

用户（2026-12-09）要求的计费维度之一：**遥感设备温湿度 / 风阻**。

- 设备温度（℃）
- 设备湿度（%）
- 风阻（N）

与 M0b 环境气象（外界 ambient 气象，刀 6 已落库 `env_weather_daily`）区分：本维度是**遥感载荷设备自身**的环境读数，非外界气象。

## 2. 现有设计模型映射

| 模型（ROADMAP） | 落地现状 | 是否覆盖本维度 |
|---|---|---|
| M0b 环境气象机制 | `ENVIRONMENT_STATUS(30002)` + 刀 6 落库 | 否（ambient 气象） |
| M3 感知成像增强（遥感载荷抽象 NDVI/温度场） | `ThermalDataMsg`（场景温度）、`MultispectralDataMsg` | 否（观测场景温度，非设备自身） |
| M4 硬件数据接入抽象（LiDAR/IMU 融合） | 传感器抽象体系已有（`VisionSource`/`AerialSensingSource`） | 部分（IMU 温度见下） |

最接近的现成件：

- `ImuDataMsg.tempC`（msgId 30021）— IMU 设备温度，已由 drone-sim 下传，但 `HardwareDataController` 仅缓存供 REST 查询，**不落历史**。
- `PayloadStatus`（msgId 30006）— 载荷重量 / 抛投状态，**无环境字段**。

**缺口**：没有任何设计模型定义「遥感设备自身湿度」或「风阻」遥测字段。msgId 自定义段已用到 30064（THERMAL_HOTSPOT），**30065 为下一个空闲**。

## 3. 建议数据源（新消息）

新增 `PAYLOAD_ENV_STATUS`（msgId **30065**，私有方言段 30064+ 增长段，LEN 10）：

| 偏移 | 字段 | 类型 | 单位/精度 |
|---|---|---|---|
| 0 | deviceTempC | I16 | 0.01℃（×100） |
| 2 | deviceHumidity | U8 | % |
| 3 | windResistance | U16 | 0.01N（×100） |
| 5 | payloadType | U8 | 载荷类型枚举 |
| 6 | reserved | U8×4 | — |

- drone-sim 生成器按 1Hz 下传（与 `PayloadStatus` 同节奏）。
- cloud-backend：`TelemetrySnapshotListener` 新增 `onPayloadEnvStatus` → 写 `DroneSnapshot` 三个新字段。

## 4. 风阻口径（待定）

- **A. 直接遥测**：drone-sim 按 `0.5·ρ·v²·Cd·A` 计算后上报（ρ 空气密度、v 相对风速、Cd 阻力系数、A 迎风面积）。
- **B. 后端推算**：仅上报风速 / 姿态，后端按公式算。

推荐 **A**（口径单一、可审计），但 Cd / A 需产品给默认值。

## 5. 落库模式（复用刀 6）

- 新表 `env_payload_daily`（V50）：`tenant_id × period_day` 唯一，存样本数、去重机数、avg/max 设备温度、avg 湿度、avg/max 风阻、dominant payloadType、computed_at。
- `EnvPayloadLedgerService` 每 5min 采样 `registry.all()`，每日 **03:35** 对前一日幂等 upsert（错开 03:15 计量 / 03:20 无人机状态 / 03:25 环境气象 / 03:30 保留清理）。
- `GET /api/v1/payload-env`（OBSERVER 租户隔离）；`LicenseModuleMap` 登记 fleet；`check-statefulness` 域 18。
- 端点 438→439、控制器 86→87、单测 +6 文档同步。

## 6. 待决策点

1. 湿度来源：设备自身湿度传感器是否存在？（现仓无此数据源，需确认是真遥测还是模拟）
2. 风阻口径 A / B + Cd / A 默认值
3. 是否以 IMU 温度替代 / 补充为设备温度来源
4. msgId 30065 确认

## 7. 工作量

跨 mavlink-core（新消息 + CRC）+ drone-sim（生成器）+ cloud-backend（listener + 快照 + 台账 + 端点 + 测试），约一刀半；纯代码切片，可独立 worktree + PR + 单独合并授权。
