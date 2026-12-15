# 试点部署手册（单站点 · 30 天）

> 适用：电力/能源集团自建巡检首单试点，1 个站点、3–5 架 PX4/ArduPilot 真机、
> 1 个真实机巢、1 套真实 Mesh 或卫星链路、UOM 测试账号。
> **本文只写部署与凭据注入；试点准入顺序门见 `docs/pilot-admission-checklist.md`。
> 真实 UOM 对端、严格签名的真机互通、机巢厂商固件差异仍属外部联调项，部署完成
> 不等于这些验收已通过。**

## 1. 两种部署形态

| 形态 | 适用 | 入口 |
|---|---|---|
| Docker Compose 单机 | 1 个站点、20 架以内、快速试点 | `deploy/docker/docker-compose.yml` |
| Helm / K8s | 客户已有集群、需要滚动升级/回滚 | `deploy/helm/nexussky` |

两种形态都要求 **PostgreSQL + 凭据管理器**；Compose 自带 PG/Redis，Helm 默认不部署 Redis
（Redis 仅限流器使用，失联优雅放行），PG 按客户环境接入。

## 2. 凭据注入总则

- 只从 **环境变量 / K8s Secret / 密钥管理器** 读取；`values.yaml`、Compose 文件、
  脚本、文档和聊天记录都不得出现真实凭据。
- Helm 的敏感值用 `--set-string` 或 `-f` 指向密钥管理器生成的文件；不要把带真实值的
  `my-values.yaml` 提交到仓库。
- 进程命令行不要出现口令。后端 MQTT 口令通过
  `AEROFLEET_DOCK_MQTT_PASSWORD` 环境变量注入；Helm 会把它渲染进 Secret。
- 轮换凭据 = 改 Secret/环境变量后滚动重启；不要改代码里的默认值。

## 3. 必备环境变量

### 3.1 基础

| 变量 | 说明 |
|---|---|
| `AEROFLEET_JWT_SECRET` / `AEROFLEET_SECURITY_JWT_SECRET` | ≥32 字符，生产必填 |
| `AEROFLEET_ENCRYPTION_KEY` | 凭据加密密钥，生产必填 |
| `AEROFLEET_USERS` | 降级内置用户；prod 登录主要走 DB 用户 |
| `SPRING_DATASOURCE_PASSWORD` | PG 口令 |
| `AEROFLEET_SECURITY_BOOTSTRAP_ADMIN_PASSWORD` | 首次 ADMIN 引导口令；建好后应轮换/清空 |

### 3.2 MAVLink 链路签名（C5）

| 变量 | 说明 |
|---|---|
| `MAVLINK_SIGNING_ENABLED` | prod 自 2026-12-02 默认 `true`（permissive）；staging 为 `true`（strict）；dev/test 默认 `false` |
| `MAVLINK_SIGNING_REJECT_UNSIGNED` | prod 默认 `false`（不拒未签名帧，只计数）；staging 为 `true`（strict） |
| `MAVLINK_SIGNING_SECRET_KEY` | 单密钥模式；prod 无默认值，**必须注入**，否则启动失败；必须与机载/地面端完全一致 |
| `MAVLINK_SIGNING_KEY_STORE` | 多机密钥库路径；不配则单密钥 |

打开 **strict**（`reject-unsigned=true`）前必须确认：**链上所有端点都已配置同一密钥**。
MAVLink v2 签名块没有 key id，strict 打开即硬切换、没有宽限期；未换密钥的机队会被整体拒绝。
prod 当前是 permissive：签名开启但未签名帧只计数、不拒绝，适合先观察 `unsigned` 归零再切 strict。
密钥轮换端点与运维顺序见 `README.md` 的 C5 段、`docs/signing-prod-rollout.md` 和
`docs/deployment-guide.md`。

### 3.3 CAAC UOM（C1）

| 变量 | 说明 |
|---|---|
| `AEROFLEET_REGULATOR_SINK_TYPE` | 试点真实对接填 `uom`；演练可填 `sim` |
| `AEROFLEET_REGULATOR_UOM_BASE_URL` | UOM 测试环境地址；留空用代码默认 |
| `AEROFLEET_REGULATOR_API_KEY` | 对端分配的 API Key（若协议要求） |
| `AEROFLEET_REGULATOR_SIGNING_KEY` | 请求签名密钥（若协议要求） |

`prod/staging` 不填 sink type 会因无 `RegulatorReportSink` bean 启动失败（fail-closed）。
真实联调还需要：对接主体、UOM 测试账号、API 文档/字段差异、网络白名单。仓内
`scripts/e2e-regulator.ps1 -SinkType uom` 已用真实 `UomReportSink` 打 regulator-sim
验证装配链，但**不等于真实 UOM 已联调**。

### 3.4 机巢 MQTT（F2）

| 变量 | 说明 |
|---|---|
| `AEROFLEET_DOCK_TRANSPORT` | `sim`（默认）或 `mqtt` |
| `AEROFLEET_DOCK_MQTT_BROKER_URL` | `tcp://broker:1883` 或 `ssl://broker:8883`；`mqtt` 时必填 |
| `AEROFLEET_DOCK_MQTT_USERNAME` | broker 用户名；空=匿名 |
| `AEROFLEET_DOCK_MQTT_PASSWORD` | broker 口令；只走 Secret，不写命令行 |
| `AEROFLEET_DOCK_MQTT_CA_CERT_PATH` | 私有 CA PEM；空=JVM 默认 truststore |
| `AEROFLEET_DOCK_MQTT_CLIENT_CERT_PATH` | mTLS 客户端证书 PEM（可选） |
| `AEROFLEET_DOCK_MQTT_CLIENT_KEY_PATH` | mTLS 客户端私钥：**未加密 PKCS#8 PEM**（可选，须与证书成对） |

当前边界：
- 已用 **自签 CA + 双向 TLS + 用户名/口令** 的 mosquitto 跑通真后端
  `transport=mqtt` + 设备侧对端（`scripts/e2e-dock-mqtt.ps1`，16 条断言；证书与
  口令每次运行随机生成，不落仓库）。
- 证书路径配在 `tcp://` 下会启动失败（避免“以为开了 TLS 实际没有”）；只给
  client cert/key 其中一半也会拒启。
- `ssl://` 强制校验对端证书的 hostname/IP SAN（Paho
  `setHttpsHostnameVerificationEnabled(true)`）；broker 证书 SAN 必须覆盖部署时
  使用的主机名/IP，私有 CA 签发的“别的主机证书”也会被拒。
- 加密私钥（PKCS#12/带口令 PKCS#8）不支持；先用
  `openssl pkcs8 -topk8 -nocrypt` 转换。`client.crt` 若含中间证书，按
  “叶证书在前、CA 在后”排列。机巢厂商固件字段差异、真实 OSD 时序/TLS
  实现仍需真机巢联调。

## 4. Helm 部署

### 4.1 渲染前门禁

```bash
# 基础 lint（值用本地临时串，不要提交）
helm lint deploy/helm/nexussky \
  --set security.jwtSecret="$LOCAL_JWT" \
  --set security.encryptionKey="$LOCAL_ENC" \
  --set database.password="$LOCAL_DB"

# 干跑核对：sim 形态不应出现任何 AEROFLEET_DOCK_* / AEROFLEET_REGULATOR_*
helm template pilot deploy/helm/nexussky ... > /tmp/render.yaml
```

chart 会在模板阶段拒绝：
- `dock.transport` 不是 `sim|mqtt`；
- `dock.transport=mqtt` 但 `dock.mqtt.brokerUrl` 为空；
- `dock.mqtt.password` 非空但 `dock.mqtt.username` 为空（Paho 会静默忽略口令）。

### 4.2 推荐：外部 Secret + Helm 只传非敏感值

**不要用 `--set` 传密钥**：Helm 会把 user-supplied values 原样存进 release Secret，
且 `helm upgrade` 运行期间 argv 对同机进程可见；`helm get values` 还会把它们回显。

先由 external-secrets / SealedSecret / Vault 在 release 命名空间生成一个 Secret
（推荐名称 `nexussky-pilot-secrets`）。密钥管理器渲染的 env 文件至少包含：

```text
AEROFLEET_JWT_SECRET=<from-secret-manager>
AEROFLEET_SECURITY_JWT_SECRET=<from-secret-manager>
AEROFLEET_ENCRYPTION_KEY=<from-secret-manager>
AEROFLEET_USERS=<from-secret-manager>
AEROFLEET_SECURITY_BOOTSTRAP_ADMIN_PASSWORD=<from-secret-manager>
SPRING_DATASOURCE_USERNAME=aerofleet
SPRING_DATASOURCE_PASSWORD=<from-secret-manager>
# 按需：MAVLINK_SIGNING_SECRET_KEY / AEROFLEET_REGULATOR_API_KEY /
#       AEROFLEET_REGULATOR_SIGNING_KEY / AEROFLEET_DOCK_MQTT_PASSWORD
```

```bash
# 只在密钥管理器已生成文件时执行；文件不要进仓库/工单/聊天
kubectl create namespace nexussky --dry-run=client -o yaml | kubectl apply -f -
kubectl -n nexussky create secret generic nexussky-pilot-secrets \
  --from-env-file=/run/secrets/nexussky-pilot.env

helm upgrade --install pilot deploy/helm/nexussky -n nexussky --create-namespace \
  --set existingSecret=nexussky-pilot-secrets \
  --set cloudBackend.springProfile=prod \
  --set cloudBackend.regulatorSinkType=uom \
  --set cloudBackend.regulator.uomBaseUrl="$UOM_BASE_URL" \
  --set dock.transport=mqtt \
  --set dock.mqtt.brokerUrl="ssl://mqtt.example.internal:8883" \
  --set dock.mqtt.username="nexussky-pilot"
```

`existingSecret` 非空时 chart **不再渲染自己的 Secret**，Deployment 直接
`envFrom` 该外部 Secret；Helm values 里只有名称和非敏感配置。

mTLS / 私有 CA 另用一个 Secret（证书不是“口令”，但仍按密钥材料挂载）：

```bash
kubectl -n nexussky create secret generic nexussky-dock-mqtt-tls \
  --from-file=ca.crt=/run/secrets/dock-ca.crt \
  --from-file=client.crt=/run/secrets/dock-client.crt \
  --from-file=client.key=/run/secrets/dock-client.pkcs8.key

helm upgrade --install pilot deploy/helm/nexussky -n nexussky \
  --set existingSecret=nexussky-pilot-secrets \
  --set cloudBackend.springProfile=prod \
  --set cloudBackend.regulatorSinkType=sim \
  --set dock.transport=mqtt \
  --set dock.mqtt.brokerUrl="ssl://mqtt.example.internal:8883" \
  --set dock.mqtt.tls.secretName=nexussky-dock-mqtt-tls \
  --set dock.mqtt.tls.caFile=ca.crt \
  --set dock.mqtt.tls.clientCertFile=client.crt \
  --set dock.mqtt.tls.clientKeyFile=client.key
```

（真实 UOM 时把 `regulatorSinkType` 改为 `uom` 并加 `regulator.uomBaseUrl`，
与上一节一致；这里只演示机巢 TLS 追加项。）

chart 把该 Secret 只读挂到 `/etc/nexussky/mqtt-tls`，并注入三个
`AEROFLEET_DOCK_MQTT_*_PATH`。只做服务端认证时省略两个 client 参数即可。

核对（只列键名，不打印值）：

```bash
kubectl -n nexussky get secret nexussky-pilot-secrets -o json | jq '.data | keys'
```

> **chart 管理 Secret 的退路**：不设 `existingSecret` 时 chart 仍会生成 Secret，
> 但敏感值必须经 `--set` 传入，会落入 Helm release 元数据。仅限隔离测试环境；
> 生产优先上面的 external-secrets 路径，且不要执行/转发 `helm get values` 输出。

### 4.3 Docker Compose 示例

```bash
cd deploy/docker
export AEROFLEET_DOCK_TRANSPORT=mqtt
export AEROFLEET_DOCK_MQTT_BROKER_URL=ssl://mqtt.internal:8883
export AEROFLEET_DOCK_MQTT_USERNAME=nexussky-pilot
export AEROFLEET_DOCK_MQTT_PASSWORD="$(secret-tool lookup service nexussky-dock-mqtt)"
export AEROFLEET_DOCK_MQTT_CA_CERT_PATH=/etc/nexussky/mqtt-tls/ca.crt
export AEROFLEET_DOCK_MQTT_CLIENT_CERT_PATH=/etc/nexussky/mqtt-tls/client.crt
export AEROFLEET_DOCK_MQTT_CLIENT_KEY_PATH=/etc/nexussky/mqtt-tls/client.key
export AEROFLEET_REGULATOR_SINK_TYPE=uom
export AEROFLEET_REGULATOR_UOM_BASE_URL=https://uom-test.example
export AEROFLEET_REGULATOR_API_KEY="$(secret-tool lookup service nexussky-uom-api)"
docker compose config -q          # 先校验插值，不启动

# 证书目录用 override 只读挂载（主 compose 不默认把宿主机目录挂进后端）
cat > compose.tls.yml <<'YAML'
services:
  cloud-backend:
    volumes:
      - ./mqtt-tls:/etc/nexussky/mqtt-tls:ro
YAML
docker compose -f docker-compose.yml -f compose.tls.yml up -d
```

## 5. 部署后验证（无真机部分）

按顺序跑仓内模拟器套件，任何一红先修部署/配置，不要把问题带到现场：

```bash
mvn -B -DskipTests package
powershell -ExecutionPolicy Bypass -File scripts/e2e-signing.ps1 -SkipBuild
powershell -ExecutionPolicy Bypass -File scripts/e2e-regulator.ps1 -SkipBuild -SinkType uom
powershell -ExecutionPolicy Bypass -File scripts/e2e-dock-mqtt.ps1 -SkipBuild
```

整栈预演（8 条链一次跑完并生成证据包）：

```bash
powershell -ExecutionPolicy Bypass -File scripts/e2e-pilot-rehearsal.ps1 -SkipBuild
# 产物：artifacts/pilot-rehearsal/<timestamp>/report.{json,md} + 各 suite 日志
```

覆盖：签名、UOM `uom-sink`、机巢 mTLS、航线模板、缺陷工单、审批分派、Mesh、RID。
报告会把每项映射到 G4，并明确标注 `mechanism` / `partial` / `not-covered`：
**仿真预演不能替代 G4 现场实测**（G4-5/9/10 无覆盖，G4-1/2/4/6/7/8 只有机制证据）。

2026-12-10 本机整栈预演：**8 个 suite 全 PASS，合计 176 条断言**
（signing 43 / regulator-uom 37 / dock-mTLS 16 / route 16 / defect 25 /
approval 17 / mesh 8 / rid 14）。产物在 gitignored 的
`artifacts/pilot-rehearsal/<timestamp>/`。

已实测口径（2026-12-09）：
- 签名：6 场景 43 PASS / 0 FAIL；
- UOM uom-sink：FR-31~40 共 37 PASS / 0 FAIL（对 regulator-sim）；
- 机巢 MQTT：mTLS + 真后端 + 设备侧对端 16 PASS / 0 FAIL。

这些套件证明**本仓装配链与协议形状**，不证明厂商真机互通。

## 6. 现场联调检查

| 项 | 通过判据 | 失败先查 |
|---|---|---|
| 飞机上线 | `/api/v1/drones` 出现全部 sysid，在线率稳定 | UDP 14550、防火墙、机载端点地址 |
| 签名 | 日志 `signing: verified` 持续增长，`rejected/unsigned=0` | 密钥是否完全一致、时间戳回放、机载是否支持 v2 |
| UOM | verify/activate/telemetry 状态与对端记录一致 | 测试账号、API 文档差异、网络白名单、系统时间 |
| 机巢 | OSD 上线、开/关门走 `services→services_reply`、超时 504 可解释 | broker ACL、SN、物模型 method、TLS/CA |
| 链路 | Mesh/卫星切换不中断任务，重连后遥测续传 | 路由、带宽、重连退避 |

## 7. 观测与回滚

- 签名：`signing: verified=/rejected=/unsigned=` 日志与 `aerofleet.signing.*` 指标；
  突然出现 `rejected` 增长先停飞排查密钥/端点，不要先关掉 `reject-unsigned`。
- UOM：看 `RegulatorReportSink` 重试日志与队列深度；4xx 不重试、5xx 退避。
- 机巢：命令超时如实 504；不要让前端把 504 当成功。
- Helm：用 `sha-<short>` 镜像 tag + `helm rollback`；Compose：保留上一版镜像 tag
  与 `.env` 的密钥引用，回滚只换镜像/配置，不在现场改库结构。

## 8. 明确不在本手册范围

- 多站点铺开、全自动飞行、地方低空平台总集；
- 真实 UOM 已联调、严格签名已在客户全机队生效的宣称；
- 机巢私有 CA/TLS 的自动注入（当前需镜像 truststore 或内网 TLS 终止）；
- 按角色的 API 权限（产品角色只是导航预设，RBAC 仍是 ADMIN/OPERATOR/OBSERVER）。
