# 发布 Runbook（NexusSky）

面向运维/发布负责人的端到端发布手册。每一步都对应仓库里**已存在的脚本或 CI job**，
本手册不引入新工具，只把「按什么顺序、跑什么命令、看什么信号」写清楚。

> 口径：本手册描述的是**发布机制**，不是性能/可用性承诺。生产体量 RTO/RPO 见
> `docs/rollback-runbook.md`（待真实库规模演练后填实测值）。

---

## 1. 发布前（pre-flight，本地）

| 步骤 | 命令 | 通过信号 |
|---|---|---|
| 版本号对齐 | `python scripts/set-release-version.py <X.Y.Z> --dry-run` | 报告将要改的各模块 `pom.xml` 父版本、`sdk-python/setup.py`、`sdk-python/aerofleet_sdk/__init__.py::__version__`，无报错 |
| 版本一致性 | `python scripts/check-release-version.py --check` | 各处版本彼此一致 |
| 测试计数 | `python scripts/check-test-count-docs.py` | 「全部一致」 |
| 全部门禁 | 见 §2（与 CI `Repository gates` 对应） | 各脚本逐个返回 0 |
| CHANGELOG | 手动在 `CHANGELOG.md` `## [Unreleased]` 下补条目 | `check-repo-hygiene` 通过 |

`set-release-version.py` 会**先 dry-run 看影响面**，确认后再去掉 `--dry-run` 落盘。
tag 以 `v` 开头（`vX.Y.Z`），产物版本不带 `v`（脚本内部处理）。

---

## 2. 本地门禁（与 CI `Repository gates` 对应）

CI 的 `Repository gates` job 跑的本地对应物。发布前必须全绿：

```powershell
# 仓库根目录，PowerShell
$py = 'E:\dev-tools\python-3.14.3\python.exe'
& $py scripts/check-repo-hygiene.py
& $py scripts/check-test-count-docs.py
& $py scripts/check-claimed-endpoint-count.py
& $py scripts/check-doc-counts.py
& $py scripts/check-selftest-coverage.py
& $py scripts/check-positioning-facts.py
& $py scripts/check-empty-catch.py
& $py scripts/check-destructive-migration.py
& $py scripts/check-doc-endpoints.py
& $py scripts/check-doc-config-keys.py
& $py scripts/check-config-keys.py
& $py scripts/check-api-field-contract.py
& $py scripts/check-frontend-endpoints.py
& $py scripts/check-dependency-versions.py
& $py scripts/check-java-level.py --list
& $py scripts/check-npm-audit.py --self-test
& $py scripts/check-maven-incantations.py
```

完整清单位于 `scripts/` 目录与 `Repository gates` job（`.github/workflows/ci.yml:73` 起）；
多数脚本支持 `--self-test`（先证明门禁能拦真事故、不误拦干净态），少数（如
`check-maven-incantations.py`、`check-dependency-versions.py`）只有缺省调用。

> `check-test-count-docs.py` 读的是**本地 surefire 报告**。刚 rebase/merge 过、还没跑
> `mvn test` 时，产物比源码旧，门禁会报「不一致」——这是产物过期，不是代码问题。
> 先 `mvn -o test` 再跑，或直接以 CI 的 `Docs test-count gate`（fresh 构建）为准。

---

## 3. CI 流水线职责（`.github/workflows/ci.yml`）

| Job | 负责 |
|---|---|
| `Java cloud-backend` / `Java drone-sim` / `Java link-sim` / `Java mavlink-core` / `Java orchestration-core` / `Java regulator-sim` / `Java sdk-java` | 各模块编译 + 全量测试 |
| `GCS Web` / `GCS Web E2E (Playwright)` / `UI Audit (Headless Chrome)` | 前端构建 + E2E + UI 审计 |
| `Security Scan` | **npm audit 全量**（含 devDependencies，`--audit-level=high`）+ **Trivy fs 扫描**（`aquasecurity/trivy-action@v0.36.0`，severity CRITICAL,HIGH） |
| `Docker Build & Push (cloud-backend/drone-sim/gcs-web, ...)` | 三镜像构建 + 推注册表 |
| `Dependency Version Gate` / `Mutation baseline gate` / `Docs test-count gate` / `Compose artifacts consistency` / `E2E DB upgrade drill` 等 | 专项门禁 |
| `PR Title Check` | PR 标题符合 conventional commits（`amannn/action-semantic-pull-request@v5`） |

所有第三方 action **钉版本**（trivy-action 钉 `v0.36.0`，不再用 `@master`，理由见
`ci.yml:2191-2201` 的供应链注释）。

---

## 4. 镜像构建与标签

三个镜像，各自由独立 job 构建：

| 镜像 | Dockerfile | 服务（compose） |
|---|---|---|
| `nexussky/cloud-backend` | `deploy/docker/Dockerfile.cloud` | cloud-backend |
| `nexussky/drone-sim` | `deploy/docker/Dockerfile.sim` | drone-sim |
| `nexussky/gcs-web` | `deploy/docker/Dockerfile.web` | gcs-web |

**标签策略**（`ci.yml:2372-2374` 的 `docker/metadata-action@v5`）：

- `latest`：**仅** master push 时产生（`type=raw,value=latest,enable=${{ push && ref=='refs/heads/master' }}`）。
  历史上曾无条件推 `latest`，导致任意绿 PR 覆盖 master 的 `latest`（见 `ci.yml:2367-2371` 注释），已修。
- `sha-<short>`：每次构建（push 与 PR 都产生），**不可变**。

**本地复现构建**（验证 Dockerfile 能出镜像，不推注册表）：

```bash
docker buildx build -f deploy/docker/Dockerfile.web \
  --build-arg BASE_REGISTRY=docker.io/library \
  -t nexussky/gcs-web:dryrun --load .
# 另两个镜像把 -f 换成 Dockerfile.cloud / Dockerfile.sim，tag 换成对应名
```

> `--build-arg BASE_REGISTRY` 覆盖基础镜像前缀，交付默认 `docker.io/library`；
> CI 通过它切到公共镜像代理，规避共享 runner IP 的 Docker Hub 匿名拉取限流。

---

## 5. 镜像固定（生产不要用 latest）

`deploy/docker/docker-compose.yml` 已用环境变量形式：

```yaml
image: nexussky/cloud-backend:${NEXUSSKY_IMAGE_TAG:-latest}
```

**生产固定**：部署时设 `NEXUSSKY_IMAGE_TAG=sha-<short>`（取对应 master commit 的
`sha-` 标签），让部署可复现、可精确回滚。`latest` 只用于本地 `docker compose up`
的便利默认。`docs/deployment-guide.md` 的示意片段已同步为 env 形式。

---

## 6. SDK 发布（`.github/workflows/release.yml`）

打 `v*` tag 触发，按顺序：

1. **版本对齐校验**：`set-release-version.py <TAG_VERSION>` + `check-release-version.py --tag <TAG>` + `--check`。
2. **构建 + GPG 签名 + Maven deploy**：`mvn -pl sdk-java -P release deploy`，签名密钥来自仓库 secret（`GPG_KEY_ID` / `GPG_PASSPHRASE`）。
3. **SBOM（CycloneDX）**：`trivy-action@v0.36.0` 扫 `sdk-java/target`（jar + sources + javadoc）。
4. **GitHub Release**：notes 取 `CHANGELOG.md` 对应版本小节（`awk` 提取），缺则 `--generate-notes`；上传 jar/asc/sdk-python/sbom。

> SDK 发布细节（旧流程为何废弃、`publish-maven.sh` 与 `-P release` 的关系）见
> [`docs/RELEASE.md`](RELEASE.md)；本文只做流程索引。

---

## 7. 发布后核对

- [ ] `gh release view <TAG>` 存在，assets 齐全（jar、asc、sdk-python、sbom）。
- [ ] 三镜像的 `sha-<short>` 标签已推（`docker buildx imagetools inspect` 或注册表 UI）。
- [ ] 生产 compose 的 `NEXUSSKY_IMAGE_TAG` 指向本次 `sha-<short>`。
- [ ] `Security Scan` 在该次 master push 上绿（npm audit 无 high+ 未豁免、Trivy 无 CRITICAL/HIGH）。

---

## 8. 回滚

- **镜像**：把 `NEXUSSKY_IMAGE_TAG` 指回上一个 `sha-<short>`，重启 compose。不可变标签保证旧镜像仍可拉。
- **SDK**：GitHub Release 不删，Maven 已推版本不可覆盖（仓库纪律）；有问题的版本在 CHANGELOG 标注。
- **schema 回滚 / 数据回滚**：见 `docs/rollback-runbook.md`（前向修复迁移 + 备份恢复，含分区切换与回滚预案）。
