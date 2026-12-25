# 决策记录（2026-12-23）：产品裁决清单 D1–D8

> **性质**：用户在 2026-12-23 对「待产品/定位裁决清单」拍板「全部按推荐」；
> 本文件记录 8 项裁决的现状、推荐方案与落地去向，**只记录裁决与边界**，实现细节见对应 PR/CHANGELOG。
> 如与代码/文档冲突，以代码与现行文档为准。

---

## D1 · prod 忘配 license key = 静默送出永久完整版

**现状**：`application-prod.properties` 开了 `aerofleet.license.enabled=true` 但未强制 license key；
空 key 时 `LicenseService` 回落到「全模块、永不过期、设备/调用不限」开发版授权，且正规部署链路
（Helm/k8s/compose）没有注入 license 的通道。

**裁决（推荐方案 A）**：prod + `license.enabled=true` + 空 key → 拒绝启动（与 jwt-secret 同口径）；
dev/test profile 与显式 `aerofleet.license.enabled=false` 保持宽松；配守卫测试钉住。

**落地**：PR #458（`LicenseInterceptor` 构造器启动守卫 + `LicenseService.isUnlicensed()`；
注入通道 `AEROFLEET_LICENSE_KEY` / `AEROFLEET_LICENSE_PUBLIC_KEY`；Helm/k8s/compose/trial 清单 +
占位凭据门禁链；`ci-integration-test.sh` Pass C-0 新增缺 license key 真 jar 腿；CHANGELOG）。
**状态**：已提交 PR，待合并。

## D2 · 冻结的 M11/M12/M13 恰是「完整版 100–200 万」的卖点

**现状**：§1.5（2026-11-29）冻结 M11/M12/M13「不进定价档承诺」，但 §5.1.1 完整版 `advanced`
（数字孪生/城市孪生/AI 决策/语音/多光谱）与 `network` 边缘计算正是这些冻结能力。

**裁决（推荐方案 A）**：完整版重定义——卖点 = 基站/卫星中继（`network`）+ 专属运维 + 定制额度 +
解冻优先权；冻结项标注「研发预览，正式交付需解冻条件达成」；价格改按定制议价（参考原 100–200 万/年）。

**落地**：`docs/PRODUCT-POSITIONING.md` §5.1、§5.1.1；`docs/customer-onboarding-guide.md` §4.3.1；
`docs/pricing-strategy.md` §2.3。CHANGELOG 文档批。
**状态**：文档已改（docs 批）。

## D3 · SLA/高可用承诺 vs 刻意单副本

**现状**：Helm `replicaCount: 1`（注释：需要多副本前先引入 ShedLock/leader election——全检 #31）；
但 onboarding-guide 与 pricing-strategy 承诺「K8s 多节点高可用、多副本、负载均衡」「99%–99.9% 可用性」。

**裁决（推荐方案 A + B 挂延伸闸门）**：SLA 口径改为可兑现的「响应时间 SLA（4 小时响应 / 升级窗口 /
备份 RTO）」，删除可用性百分比；多副本 HA 挂延伸闸门后立项（先 ShedLock/leader election +
13 个内存态服务状态外移）。

**落地**：`docs/PRODUCT-POSITIONING.md` §5.3、§7.3；`docs/customer-onboarding-guide.md` §4.3.3/4.3.4/4.4/5.3/6.4；
`docs/pricing-strategy.md` §2.3/§8.1/§8.2/§8.4/附录 A。
**状态**：文档已改（docs 批）。

## D4 · 「多租户已完成」的边界口径

**现状**：`/rid/status`、`/mesh/topology`、`/mesh/links`、`/celltowers`（+`/handovers`）、
`/emergency-command` 等为无租户过滤的全局聚合列表（内存态单实例视角）。

**裁决（推荐方案 A）**：文档拆两句话——「账户/设备/任务/调度核心域 = 已落地租户隔离；
全局基础设施视图（拓扑/基站/应急态势）= 单实例运营视角，仅 ADMIN」；并把这些端点收紧到 ADMIN 角色。

**落地**：
- 代码 PR #459：6 个全局列表端点方法级 `@RequireRole(Role.ADMIN)`（`MeshController#getTopology/#getLinks`、
  `CellTowerController#getAllTowers/#getHandoverHistory`、`RidController#getAllStatus`、
  `EmergencyCommandController#list`）；`HttpAuthChainTest` 新增 `globalInfrastructureViewsAreAdminOnly`
  （OPERATOR/OBSERVER→403、ADMIN→200）；`docs/security-design.md` §2.4。
- 文档批：`docs/PRODUCT-POSITIONING.md` §1.4、§7.2 多租户行备注。
**状态**：代码 PR #459 已提交；文档批已改，待合并。

## D5 · 镜像仓库迁至 Org 命名空间（ghcr.io/originnexuscore/nexussky）

**裁决（推荐方案 A，P2）**：首个付费客户前迁 GitHub Org 命名空间（客户=0 时零成本窗口；
客户部署后迁移 = pull secret/manifest 断裂）。品牌侧（`io.aerofleet` 包名 vs NexusSky、
`aerofleet.io` 域名）不一起动——包名客户不可见，等首客户再统一对外品牌。

**落地（2026-12-25）**：仓库 `Levango7/NexusSky` → **`OriginNexusCore/NexusSky`**（org admin 授权迁移）；
全部镜像引用改为 `ghcr.io/originnexuscore/nexussky/<module>`（ci.yml `images:`、Helm `imageRegistry`、
`deploy/k8s/*.yaml`、`deploy/argo-rollouts/*`、tencent-trial compose / deploy.sh / .env.example）；
`release.yml` 的发布守卫同步为 `github.repository == 'OriginNexusCore/NexusSky'`；文档与元数据里的仓库 URL 同步。
说明：Actions 的 `GITHUB_TOKEN` 只能推仓库 owner 命名空间 ⇒ 先转仓（现 owner=OriginNexusCore）CI 才能推 org 包；
JitPack SDK 坐标随 owner 变为 `com.github.OriginNexusCore.NexusSky`，`sdk-java/README.md` 的旧坐标说明待 SDK 发布时统一核（本批未实测 JitPack 构建）。
**状态**：已落地（PR 待合）。

**2026-12-26 复核收口**（D5 遗留三项）：
- Argo rollout 固定 digest：`deploy/argo-rollouts/cloud-backend-rollout.yaml` 的
  `@sha256:d4d1653a…`（2026-12-20 取自旧命名空间 latest）已复核更新为
  `@sha256:b4414b89…`——master run `51842311757`（head `13ef909c`）推
  `ghcr.io/originnexuscore/nexussky/cloud-backend:{latest,sha-13ef909}` 的 manifest digest。
- JitPack 坐标：`sdk-java/README.md` 全部 `com.github.Levango7.NexusSky`
  更新为 `com.github.OriginNexusCore.NexusSky`（转仓后坐标；JitPack 实际构建
  待首个 tag 发布时验证，本批未实测）。
- Java 26 兼容 job 的 Adoptium 临时绕行已撤销：Adoptium API 恢复
  （`api.adoptium.net` 200，Temurin 26.0.2+101 可用），`distribution: corretto` 改回 `temurin`。

## D6 · commercialization-plan.md 过期

**裁决（推荐方案 A）**：报告头部加「历史快照，现行口径以 PRODUCT-POSITIONING §7 + stage-facts.json 为准」
横幅，不重写；（补充核实：`docs/commercialization-plan.md`、`docs/product-brief.md`、
`docs/competitive-analysis.md` 均已在 `scripts/check-test-count-docs.py` 的 `CURRENT_DOCS` 覆盖
范围内，测试计数受门禁约束，无需另加入）。

**落地**：`docs/commercialization-plan.md` 头部横幅。
**状态**：文档已改（docs 批）。

## D7 · GCS 无 URL 路由

**裁决（推荐方案 A）**：维持单页工作台；「可分享 URL / 深链」列为 T1 客户反馈驱动项，暂不立项
（GCS 是值班操作台，状态主体是 WebSocket 实时流，URL 化须先做状态序列化）。

**落地**：`docs/PRODUCT-POSITIONING.md` §8 第 6 条留痕。
**状态**：文档已改（docs 批）。

## D8 · ROADMAP 与冻结裁定并存误导

**裁决**：ROADMAP M11/M12/M13 三节头部各加一行指针「产品层已冻结（2026-11-29 裁定），见
PRODUCT-POSITIONING §1.5」。

**落地**：`ROADMAP.md` M11/M12/M13 节首。
**状态**：文档已改（docs 批）。
