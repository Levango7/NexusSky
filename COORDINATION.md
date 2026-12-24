# NexusSky 多 agent 协作说明

> 本仓库近期可能由多个 AI agent 并行操作（opencode CLI、ZCode CLI、WorkBuddy AI、Qoder 等）。
> 这份文档是它们之间的**共享事实源**，目的是避免两方在同一个仓库上互相覆盖。

## 一、分工现状（2026-10-26 刷新）

| Agent | 工作目录 | 角色与任务范围 | 与本仓库的文件关系 |
|---|---|---|---|
| **opencode CLI** | `F:\Nexus\NexusSky`（主树） | **主力工程线**：特性开发、e2e、CI 门禁加固、PR 合并 | 直接在仓库内读写（正常开发） |
| **ZCode CLI** | `F:\Nexus\NexusSky`（主树）或独立 worktree | 收口线：仓库卫生、缺口销账、决策登记、代理裁决用户委托的拍板项 | 直接在仓库内读写；**动手前先读 STATUS 最新声明** |
| **WorkBuddy AI** | 独立 worktree（建议 `F:/Nexus/nexussky-workbuddy`） | **偶发参与**：只读评估或独立小任务；首次参与先读 `.coord/INBOX-workbuddy.md` | 未登记占用前**只读**；要写先在 STATUS 登记开工声明 |
| **Qoder** | 无固定 worktree（历史上用完即清） | **偶发参与**：清账/审计/门禁自测线（历史交付记录最干净的一类） | 直接读写；开工前 STATUS 登记 |
| DevEco Code CLI | `F:\Agent\deveco\workspace\MyApp` | 鸿蒙界面（与本仓无文件交集） | **不碰本仓库** |

> **历史成员**：TRAE、CodeArts/Nex 会话——其历史声明保留在 `.coord/STATUS.md` 与 `.coord/GAPS.md`，
> 若重新出现按新成员对待（先登记再动手）。
> **层级规则**：用户是唯一派单源；agent 之间**平级认领**——接活前在 STATUS 开工声明登记，
> 完成后在 `.coord/INBOX-*` 回报。两个 agent 想接同一活时，**先在 STATUS 上声明的优先**。

## 二、硬性隔离规则

1. **工作目录隔离**：DevEco 系的一切产出落在 `F:\Agent\deveco\workspace\`；本仓库的代码改动只在 `F:\Nexus\NexusSky\`。任何一方需要跨目录写文件前，先在下方「沟通记录」里登记。
2. **禁止 git 操作冲突**：
   - 提交前先 `git status` 确认工作区里**没有别人的未提交改动**；若发现他人改动，不要 `git add -A`，只 `git add` 自己碰过的文件。
   - 推 `master` 前先 `git fetch origin`，若 `origin/master` 已前进（他人已推），先合并再推，不要强推。
3. **分支隔离**：并行任务各自开特性分支（如 `feat/<topic>`），完成后再合 master，避免两个 agent 同时在 master 上提交。
4. **端口隔离**：本机 8080 已被常驻 Docker 容器（opsmesh-controlplane）占用，**不是本仓库的服务，不要去 kill 它**。本项目 e2e 用 18099（后端）/ 14542（MAVLink）/ 4273（GCS preview）。
   - 另注意 **UDP 14550**：多个 worktree 同时跑 `mvn clean test` 时，设了固定端口的 Spring 上下文会互相撞（`BindException: Address already in use`，表现为**十几个测试连环报错**）。这不是代码缺陷，是并发环境噪声；跑不动时先看看是不是有别的 agent 在构建，而不是去改测试。仓内 `SprayTaskPersistenceTest:15` 已注释说明该坑与规避方式（`aerofleet.udp-port=0`）。
5. **禁止把 merge 冲突标记提交进仓库**（详见第五节）：提交前必须确认 `<<<<<<<` / `>>>>>>>` 一个都不剩。

## 三、沟通机制

两方 agent 无法直接发消息（各自 CLI 独立），用**共享文件**互告，约定：

- 文件位置：`F:\Nexus\NexusSky\.coord\`（该目录已 gitignore，不进版本库）
- 投递方式：把消息追加到 `.coord\INBOX-<agent名>.md`，并在 `.coord\STATUS.md` 更新自己的状态行
- 读取方式：开工前与提交前各读一次 `.coord\STATUS.md`；有需要对方知晓的事就投递 INBOX
- 消息格式：一段话讲清「我动了什么 / 我占了哪些文件或端口 / 我接下来要动什么」

### 状态板：「在途与占用」段由脚本生成（2026-10-12 起）

`bash scripts/coord-status.sh --write` 会把 `.coord/STATUS.md` 中被
`<!-- coord-status:begin/end -->` 包住的「在途与占用」段重写成当场实测结果：各 worktree 的
分支/sha/相对 master 的落后笔数/未提交文件数、在途 PR 及其可合并性、未合入 master 的远端分支、
以及**谁的分支还没写开工声明**。

- 只动标记块内的内容；手写的「开工声明」「规则速记」等段落不会被覆盖
- 重写是幂等的；若状态板里还留着手写的同名段，脚本**拒绝写入**并要求先迁移（防两份并存让人挑到旧的）
- gh 或网络不可用时该栏写 `UNVERIFIED`——**不会**把"没查到"报成"没有在途 PR"
- **PR 不可合并（`CONFLICTING`/`DIRTY`）时，会在该 PR 行上标 `⚠不可合并⇒Actions 不会调度`**——
  因为这种情况下 GitHub 合成不出 `refs/pull/<N>/merge`，`pull_request` 流水线**根本不会被调度**
  （零 run / 零 check suite / 零失败记录）。详见第六节
- **「开工声明」列的判定口径（2026-11-11 修）**：判「有声明」要求分支名落在一条**声明型记录**里，
  而这条记录必须由真正的**声明行**开头。旧口径是 `grep -qF "$br" "$STATUS_FILE"`（找的是**整个文件**），
  而本脚本自己生成的「在途与占用」段**必然含每一个分支名** ⇒ 命中恒为真 ⇒ 该列对所有 worktree
  **结构性恒为「有」** ⇒ 避撞车防护等于没有（实测：#264 的 owner 至今查不出来，板面却显示「有声明」）。
  现口径四条同时满足才算「有声明」：
  ① **排除自动生成块**（BEGIN…END 之间）——那一段是脚本写的，不是人的声明；
  ② 声明行必须是**真声明头**：标记（开工声明 / 接管声明 / CLAIM / 认领）**落在圆括号内**的是**旁注**
     （如「本线边界（开工声明）：…」「实证（板面有 CLAIM）：…」），**不算**声明头；
     「未认领 / 不认领 / 无人认领」这类**否定**表述也不算；
  ③ 声明记录 = 声明行**及其后续条目行**，直到下一条声明行或下一个 `## ` 标题；
  ④ 标记与分支名**不必同行**——真实板面里两者常分行（标记行与分支名可隔 7 行），
     同行匹配会把真声明判成没声明。
- **写盘前的「开工声明」列守卫（2026-11-12 加）**：`--write` 在落盘前会检查这一列**能不能被板面里人的
  手写部分解释**——① 分支名在标记块之外**从未出现**却判「有」⇒ 拒写（只能是被自动生成块自己算进去的）；
  ② 与「物理去掉标记块后重算」的结果对不上 ⇒ 拒写（末列不是由声明记录算出来的）；
  ③ 声明语料抽取失败 ⇒ 拒写（末列全体变「无声明」＝板面在说"没人开工"，另一种假绿）。
  守卫**不看分布形状**——"全是有"也可能是真的（每个人都真登记了）⇒ 不会误伤正常写入，
  也不会因为「看着像假绿」就拒写。**这一列是避撞车防护的唯一信号**：它一旦退化，板面就在说假话，
  而只有写盘这一道门能挡住假话进共享板面。
  - **语料先快照再抽取**：板面先 `cp` 一份快照，语料与守卫的重算都基于**同一份快照**
    ⇒ 「抽语料」与「写回」之间若有人改了板面，不会报出查无实据的「不自洽」。
  - **抽取失败不再被吞掉**：旧写法 `|| : > "$DECL_CORPUS"` 会把失败变成**空语料**
    （末列全体「无声明」＝另一种假绿）；现在失败**显式记下来**：`--write` 拒写、`--print/--json` 降级 exit 2。
  - **逃生口**：`COORD_SKIP_DECL_GUARD=1` 可显式跳过守卫（默认不跳，跳时会在 stderr 大声警告）——
    误报时需要有人能解冻板面，但跳过必须留痕。
  - **已知盲区（不装作没有）**：若**声明记录抽取本身**退化成「整文件 grep」，**且**该分支名在板面手写部分
    被叙述性提到过，则 ①② 都判它「有」⇒ 这一行漏检。那一层由 T11/T12 的**函数级夹具**兜底
    （判定函数本身被改坏 ⇒ T11/T12 转红）。
- 自测：`bash scripts/coord-status.sh --self-test`（**T1–T13**，重点断言"降级不得伪装成通过"、
  "该标的标、不该标的不标"，以及**「开工声明」判定可证伪**——自动生成段、叙述段、括号里的标注、
  否定表述、**括号里有别的字**的旁注里的分支名**都不算**声明，真声明必须认得出）
- **守卫的九条夹具（T13①–⑨，各自单独编号 ⇒ 变异测试能靠编号区分「哪一条判据在承重」）**：
  ① 红（块外无据却判「有」）② 红（**只是叙述**却判「有」⇒ 判据②的专属夹具）③ 红（记录里有却判「无声明」）
  ④ 绿（混合且一致 ⇒ 放行）⑤ 绿（**全是「有」但确有记录** ⇒ 防误伤，证明守卫没把分布形状当判据）
  ⑥ 红（注入的语料失败 ⇒ 拒写且文件不动）⑦ 红（**真**故障注入：假 awk 只在含 `is_claim_header` 的调用上
  `exit 3` ⇒ 证明抽取失败真的会被发现）⑧ 绿（正常写入 + **二次写入**，板面已含标记块 ⇒ 仍放行）
  ⑨ 红（**板面快照复制失败** ⇒ 语料为空 ⇒ 末列全体「无声明」⇒ 拒写且文件不动）
- 本节此前另存一份"当前状态"快照（写死 sha 与"空闲"结论），已删除：
  **同一事实不留两处**，否则两处会各自过期，而过期那份看起来更像权威

## 四、历史踩坑（给后来者）

- 多个 e2e 脚本硬编码 8080，在本机会撞常驻容器；用环境变量覆盖（`AF_BACKEND_PORT` / `AF_GCS_PORT` 等）。
- JDK17 需显式指定（`AF_JAVA` 或 `JAVA_HOME`），系统默认是 JDK8，跑 jar 会报 `class file 52.0`。
- GitHub 推送走 SSH 443：`git push ssh://git@ssh.github.com:443/OriginNexusCore/NexusSky.git master`（origin 被全局 insteadOf 重写到只读 gh-proxy）。

## 五、不要把 merge 冲突标记提交进仓库

**为什么单列一节**：这个错误的后果不是"文档难看"，而是让 CI 的计数门禁**静默失效**——
你以为它在核对，其实它一个数字都没核。

### 事故形态（2026-10-08 实际发生）

多份口径文档（`README.md` / `ROADMAP.md` / `docs/*.md`）带着未解决的
`<<<<<<< HEAD … ======= … >>>>>>> origin/master`。这些标记的来源是历次合并时
**JSX 冲突被修掉了、markdown 冲突被漏掉**，然后被后续提交一路继承：

| 提交 | 冲突标记数 |
|---|---|
| `ddd444a` | 42 处 |
| `a36c55c` | 42 处 |
| `ec4ddb5` | 42 处 |
| `e3304eb` | 42 处 |

**每次合入都重新出现，所以这是流程问题**——只清理一次治不了本，必须有门禁兜底。

### 后果链条

冲突块恰好吞掉各文档的测试规模表 → `test_table_rows()` 认不出表格行 →
逐格核对被**静默跳过** → 门禁打印"全部一致"。

而在 `ddd444a` 上实测：未加固的门禁报"全部一致"，加固后的门禁当场拒绝并说清后果。
**一个"匹配不到就不管"的校验器不是门禁，是装饰。**

### 硬规则

1. **提交前必查冲突标记**（一条命令，别靠肉眼）：
   ```bash
   git grep -nE '^(<<<<<<< |>>>>>>> )' -- . | head
   ```
   有输出就别提交。
2. **`git commit -a` / `git add -A` 前先想清楚**：冲突文件往往会连带别人的改动一起进暂存区。
3. **解决 markdown 冲突时两侧都要看**：相同侧去重即可；
   **两侧不同通常是两条不同内容，都要保留**——例如 README 里 F4「缺陷闭环」与
   F2「机巢管控」是两条独立 bullet，丢掉任一边就是丢交付说明。
4. **门禁自己也要被证明有效**：`python scripts/check-test-count-docs.py --self-test`
   用离线夹具验证「干净文档不误伤 / 数字漂移仍红 / 冲突标记必红」。
   改动门禁后务必跑一次，别让防线自己也退化成装饰。

### 已经装好的防线（2026-10-09 起生效）

- `scripts/check-test-count-docs.py`：命中冲突标记即返回非零，并说明**哪些行没被核对**
- CI `Docs test-count gate` 在下载产物**之前**先跑 `--self-test`，坏了最早暴露
- 维修方：改文档时顺手清掉历史标记（相同侧去重、不同侧全留），并跑一次 `--self-test`

<a id="ci-no-schedule"></a>

## 六、PR 不可合并 ⇒ Actions 根本不调度（"CI 没跑"的真相）

**为什么单列一节**：这个失败形态**不产生任何失败记录**——GitHub 上没有红叉、没有失败 job、
`Actions` 页签里没有这条 PR 的 run。它长得像"GitHub 挂了"或"CI 没触发"，
于是排查方向整个跑偏（有人因此去改流水线、有人因此重跑、有人因此认定是平台故障）。

### 症状

- 这条 PR 的 `pull_request` 检查**一个都没有**；`Actions` 里**没有它的 run**
- 但**第三方 App 的 check suite 照常出现**（依赖更新机器人、许可证扫描等）——这正是最容易误判的一点：
  "别人拿得到检查结果，说明 GitHub 正常"，而缺的那几项恰恰是 GitHub Actions 自己的
- `gh run list` 按 head sha 查不到任何 run；`commits/<sha>/check-suites` 里**没有 Actions 的 suite**

### 机制

`pull_request` 事件跑在 `refs/pull/<N>/merge`（base + head 合成）这个 ref 上。
**PR 不可合并时（`mergeable=CONFLICTING` / `mergeStateStatus=DIRTY`），GitHub 合成不出这个 ref**
（`git ls-remote origin refs/pull/<N>/merge` 为空、API 返回 404）
⇒ 事件**永不触发** workflow ⇒ **零 run、零 Actions check suite、零失败记录**。

反过来也成立：**一旦解掉冲突，合成 ref 立刻出现，workflow 随即被调度**——
所以"CI 静默"是"CI 不被调度"的表现，不是另一个独立故障。

### 判读四步（按顺序做，别跳步）

1. `gh api repos/<owner>/<repo>/pulls/<N> --jq '.mergeable, .mergeStateStatus'`
   → `CONFLICTING` / `DIRTY` ⇒ **命中本节**，到此为止，别再去查 GitHub 状态页
   （`UNKNOWN` 是 GitHub 还没算完 mergeability 的**暂态**，不是冲突，别误判）
2. `git ls-remote origin refs/pull/<N>/merge` → 空 ⇒ 合成 ref 确实不存在（与第 1 步互证）
3. `gh api repos/<owner>/<repo>/actions/runs?per_page=100 --jq '.[].head_sha'` → 没有该 head sha
   ⇒ 从没被调度
   （**别用 `created=>=…` 这类过滤参数**——它是无效过滤，会静默返回空列表，拿它当证据就白查了）
4. `gh api repos/<owner>/<repo>/commits/<sha>/check-suites` → 没有 Actions 的 suite ⇒ 同上

### 修复

把 master 合进分支（或 rebase），push 之后**合成 ref 出现 ⇒ run 在秒级被创建**
（实测：push 后 1m50s 出现第一个 job）。
**不用改 CI 配置，也不用重跑**——问题在分支，不在流水线。

### 旁证（2026-10-23 实测，PR #142）

- 冲突未解时：PR 为 `CONFLICTING`/`DIRTY`，`refs/pull/142/merge` 不存在，
  **该 PR 零 run、零 Actions check suite**；同期第三方 App 的 check suite 正常出现
  ⇒ 症状与"GitHub 故障"完全一致
- 解冲突并 push 后：PR 转 `MERGEABLE`，合成 ref 出现，**run `39942694142` 被创建**，
  推送后近乎瞬时 ⇒ 因果链闭合

### 同族的另一个坑：合并方式被拒 ≠ PR 已经合了

实测 `gh pr merge <N> --merge` 被拒（*"Merge commits are not allowed on this repository"*），
而同一仓库 `gh api` 报的合并方式**三种都允许**、`rulesets` 为空数组——**这个矛盾至今没有解释清楚**。
本仓 master 最近若干笔都是**单父 + `(#N)` 后缀**的线性历史 ⇒ 惯例是 `--squash`。
遇到 `--merge` 被拒可以改试 `--squash`；但**被拒不等于已合并**，合并后必须回查 PR 状态与 master tip。

### 硬规则

1. 看到"CI 没跑"，**先查 mergeability**，再查 GitHub 状态页 / runner 配额 / 网络
2. **不可合并时不要改 CI 配置**——问题在分支，不在流水线
3. 状态板「在途与占用」段里带 `⚠不可合并⇒Actions 不会调度` 的行 = 这条 PR 的 CI 不会被调度
   （`scripts/coord-status.sh` 自动标，见第三节的脚本说明）