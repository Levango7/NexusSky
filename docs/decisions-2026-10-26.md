# 决策记录（2026-10-26）

> 本轮由用户委托 ZCode 会话对积压的四个决策项统一裁决。
> 原则与本仓既有立场一致：**配置即事实不是事实**、**欠着必须带重开条件**、**决策记录与钉现状的测试同笔改动**。
> 另两条（--rtk 语义 → B 案；G-1 时区）的裁决与交付见 `CHANGELOG.md` 同日条目与 PR #169，此处不重述。

---

## 决策一：C5 第④步「动 prod」——**保持出厂关闭**（ROADMAP:355 的 ⬜ 就此落账）

**结论**：`mavlink.signing.enabled` 在 prod profile **保持 `false`**，
`MavlinkSigningConfigurationTest.prodProfileStaysDisabled` 这条测试**不改**。

**理由**：

1. 本系统**尚无 prod 机队**。strict 的唯一风险面是「未配密钥的设备整链失联」，
   而当前不存在任何一台会因此失联的真机——收益为 0，风险模型却要开始运转。
2. 打开是一次**硬切换**（签名块无 key id，没有宽限期），切换前必须完成的
   「逐机发放配置单 + 面板/告警先接好 + 回滚演练」三件事全部依赖真实机队与真实运营流程，
   现在做了也无法被真实验证。
3. 验签能力 fail-closed 且被 CI 持续验证（`UdpGatewaySigningTest` 8 例 + 变异测试），
   staging strict 已在跑——**能力就绪与行为变更可以解耦**，解耦正是这三步走设计的意义。

**重开条件**（全部满足才允许动，操作手册见 `docs/signing-prod-rollout.md`）：

1. 存在 prod 机队，且**每一台**在网设备完成密钥发放并出现在
   `GET /api/v1/mavlink/signing/provisioning` 的发放配置单上（`VERIFIED` 态）；
2. prod 先以 permissive（`enabled=true` + `reject-unsigned=false`）运行 ≥7 天，
   `aerofleet_signing_rejected_total{reason=...}` 看板与告警静默期已配置
   （注意：permissive 阶段的 `unsigned` 计数才是「有机没配密钥」的证据，strict 下恒 0）；
3. 回滚路径演练过一次：关闭开关 → 设备恢复通信（staging 演练即可）；
4. 维护窗口约定：切换与首日观察在同一个人工值守时段内完成。

**谁改谁负责**：真要翻 prod 的人必须同笔改动 `prodProfileStaysDisabled` 测试并在本文件追加决策条目——
这正是该测试存在的原因（改动会被 CI 拦下，逼出一次显式决策）。

---

## 决策二：GB 46750（2026-11-01 硬 deadline）——**技术前置已满足，真实 UOM 联调立项为下一个外部依赖主线**

**结论**：不为凑 deadline 做假动作。C2 的技术实现（OPEN_DRONE_ID_* 12900–12915 广播链路、
e2e-rid.ps1、UOM 上报形状层）已按模拟器口径闭环；deadline 的**真实口径**（「不具备运行识别
功能不应运行」针对**运行中的真实航空器**）只对真机飞行有效——本系统当前没有真机在飞，
因此 deadline 本身不构成本仓的合规违约事件，**不启动任何为赶日期而跳过真实验证的动作**。

**真实 UOM 联调就绪清单**（把「模拟器对端」推进到「真对端」前必须逐项落定，按可立即推进排序）：

| # | 事项 | 现状 | 前置 |
|---|---|---|---|
| 1 | 确定 UOM 对接主体与接口环境（监管方提供测试环境地址/账号，或经由运营人资质申请） | 无 | **外部**：需要一个真实运营主体；个人/无资质主体拿不到 UOM 测试环境 |
| 2 | `UomReportSink` 真实现适配器（当前 `sink-type` 缺省 Noop；SPI 门禁已把「未验」记成可见的账） | 接口形状已定（C1，23 文件） | #1 |
| 3 | `regulator-sim` 与真 UOM 的**协议差异比对**（6 端点请求/响应逐字段对照真实 API 文档） | regulator-sim 可注入故障，可作差异回放器 | #1 给出 API 文档 |
| 4 | RID 广播真实报文抓取比对（GB 46750 报文字段 vs OPEN_DRONE_ID_* 编码，e2e-rid.ps1 断言扩展） | 编码与官方 msgId 对齐 | 真机或符合标准的广播模块 |
| 5 | 联调通过后把 C1/C2 条目的「对端为模拟器」边界声明改为真对端口径 | ROADMAP:359 | #1–#4 |

**本仓侧可先行、不依赖外部的**：#3 的差异比对框架可先搭（拿公开的 UOM 接口规范逐字段建表），
#2 的真实现可按接口规范先写骨架 + 合同测试（SPI 门禁会把它从「未验」账里顶出来）。
建议把 #1（找对接主体）作为**用户侧行动项**推进，仓内工作与之并行。

---

## 决策三：C5 第④步「动 prod」——**已翻到第 1 步 permissive**（2026-12-02）

> 依据：`docs/评审报告 §5 阶段 0 的 0-4`（MAVLink v2 签名 prod 默认关闭）与
> §2 A-15（prod 实签 HS256、RS256 名不副实）。本条目按上文「谁改谁负责」的规程追加：
> 决策条目、钉现状的测试（`MavlinkSigningConfigurationTest.prodProfileStaysDisabled`
> → `prodProfileIsPermissive`）、CHANGELOG 同笔改动。

**结论（两件事，耦合在同一批改动里）**：

1. **MAVLink v2 链路签名**：prod 从 `enabled=false` 翻到 **`enabled=true` +
   `reject-unsigned=false`（第 1 步 permissive）**，密钥改为**无默认值**
   （`${MAVLINK_SIGNING_SECRET_KEY}`）⇒ **未注入即启动失败**。
2. **JWT 算法**：prod/staging 显式 `jwt.algorithm=RS256` 且**真的**用 RS256 签发
   （`jwt.private-key` / `jwt.public-key` 由环境变量注入，均无默认值）；
   `JwtTokenProvider` 在 prod 下**不再允许静默降级**成 HS256（缺密钥对 → 启动失败）。

**为什么现在翻**（与 2026-10-26「保持关闭」的理由不同了）：

- 那次决策的落点是"**本系统尚无 prod 机队**"，收益为 0、风险模型却要开始运转。
  现在要的**不是**开 strict，而是把**默认值**改成安全的：链路层此前在生产上
  **完全没有认证**（UDP 明文），而"关着"的好处只是"不用配密钥"，不是安全。
- permissive 的失败模式是**良性**的：没配密钥的设备照常通信，只是记进
  `aerofleet.signing.unsigned` 计数——这正是"谁还没配"的证据，也是第 2 步的判据。
- 配置即事实：此前"配置说 RS256、实际签 HS256"是**名不副实**（对称密钥 ⇒ 所有实例
  共享同一把秘密、换密钥即全员 token 失效）。把降级改成 fail-fast，不一致就不可能存在。

**仍未满足的重开条件（如实记账，不假装已满足）**——`decisions-2026-10-26` 决策一的
重开条件 1、2 **依然不满足**：

| 重开条件 | 状态 |
|---|---|
| 1. 存在 prod 机队且每台设备密钥发放完成（`GET /api/v1/mavlink/signing/provisioning` 全部 VERIFIED） | ❌ 仍无 prod 机队 |
| 2. permissive 运行 ≥7 天、unsigned 归零、看板/告警静默期就绪 | ❌ 刚翻开关，观察期未开始 |
| 3. 回滚路径演练过一次 | ✅ 可用 staging 演练（关开关即回到"四个签名 bean 一概不创建"） |
| 4. 维护窗口约定 | ⚠️ 需由运维在**首次注入密钥**的那个窗口执行 |

⇒ **因此第 2 步（strict，`reject-unsigned=true`）不随本次改动落地**，
仍按 `docs/signing-prod-rollout.md` §3 的条件单独拍板。
本次只是把 prod 放到**第 1 步**，并让"密钥缺失 ⇒ 起不来"成为硬事实。

**代价（如实写明）**：prod 现在**必须**注入
`MAVLINK_SIGNING_SECRET_KEY`（或密钥库路径）、`AEROFLEET_JWT_PRIVATE_KEY`、
`AEROFLEET_JWT_PUBLIC_KEY` 三个变量，否则**启动失败**（不是降级、不是告警）。
`AEROFLEET_JWT_SECRET` 仍需保留——它除 HS256 外还是 **license 激活码的 HMAC 密钥**。
CI 的 prod-profile 集成腿（`scripts/ci-integration-test.sh` Pass C）已同步注入。

**回滚**：把 `mavlink.signing.enabled` 改回 false（或撤掉 `MAVLINK_SIGNING_SECRET_KEY`
让它起不来）→ 签名四个 bean 一概不创建，行为与开启前逐字节一致；
JWT 侧把 `jwt.algorithm` 显式改回 `HS256` 即恢复（**不要**靠"删掉密钥对"来回滚——
那是启动失败，不是回滚）。详见 `docs/signing-prod-rollout.md` §4 与
`docs/rollback-runbook.md`。

---

## 附：本轮一并落账的裁决（详见 CHANGELOG 同日条目）

- **--rtk 语义 → B 案（上界）**：改正数新鲜窗口内真的到了才报 5/6；已由 PR #169 交付
  （含顺带修掉的 `GpsRtcmData` 解码注册死代码）。
- **G-1 flight_log 时区**：核实已于 master 修完（V29 迁移 + Instant 绑定 + CI `TZ: Asia/Shanghai` 腿），
  `.coord/GAPS.md` G-3/G-4/G-1 三条过期账由 ZCode 会话在 2026-10-26 本地销账（GAPS.md 不入库）。
