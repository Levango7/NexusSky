#!/usr/bin/env python3
"""
门禁：文档里声称的单测数必须与 surefire 实测一致。

**为什么需要它**
---------------
本仓的文档里长期写着「3230 单测全绿」，而实测早已比它高出七百多。这个数字在某个
时点是对的，此后每批新增测试都没人回来改，最后销售材料、定价文档、技术白皮书、路线图
一起对外引用了一个偏小两成的数字。

根因不是"忘了改"，而是**没有任何信号会变红**。加测试不会让文档过期这件事变红，
所以它可以过期很久。本脚本补上这个信号：用 surefire XML 的实际用例数去核对所有
**当前口径**文档里的声称值，对不上就失败。

**范围：为什么排除 CHANGELOG.md**
-------------------------------
CHANGELOG 是**历史记录**，记的是"当时是什么状态"。改写历史条目等于篡改记录——
例如 CHANGELOG 里那条「测试数 3230（实为 3787）」本身就是在描述一次历史修复，
把它改成今天的数字会让那次修复的叙述失真。故 CHANGELOG 显式排除。

同理，文档里**追述旧值**的声称也不校验：ROADMAP 里那句「此前此处写「6 轮 / 32 问题 /
3230 单测」」是引述一个已被本轮修正的错误值，把它改成今天的数字会让句子变成
"此前写的是 3994"——一句假话。见 ``RETROSPECTIVE``。

追述豁免的**粒度是片段，不是行**（2026-10-26 修，GAPS G-3）：豁免只作用于与追述标记
**同片段**的数字（片段以表格竖线、中英文标点、破折号为界）。行内**别处**的追述词不再
连带豁免当前口径的数字——「5222 单测全绿（此前为 3230 单测）」这类行里，5222 必须
照常核对、3230 仍豁免。行级豁免的年代（2026-10-13 两次独立复现，GAPS G-3）行内任何
位置出现「此前/旧值」整行逃检，偏低的历史值一路绿灯进 master。唯一保留**行级**豁免的
是含 ``commit `` 引用的行：「测试验证：3230（commit abc1234）」型历史记录的追述证据
在数字**之后**的括号里，与数字分属不同片段，按片段判会误伤。

已知局限：片段判定仍是**逐行**的。若追述句跨行、数字落在续行上（该续行的同片段不含
追述标记），该数字仍会被当当前口径校验。本仓当前命中已逐条人工核对，确认均为真正的
历史叙述；新增文档请把「追述标记 + 数字」写在**同一片段**里。

**前端用例数（2026-10-06 补）**
--------------------------
此前本脚本只读 surefire XML，即**只管 Java**。前端从 2026-10-01 起有 vitest 用例后，
它的用例数完全没有约束力——实测 README 的「168 例」已过期到 177 例，长期无人发现，
原因与上面 Java 侧同一个：加前端测试不会让文档过期这件事变红。

故新增 ``--frontend-json``：读 vitest 的 JSON 报告（``numTotalTests``），
核对文档里的前端用例数声称。与 Java 侧共用 ``CURRENT_DOCS`` 与"追述旧值"豁免，
但用**独立的、更窄的**匹配文法（``FRONTEND_CLAIM_PATTERNS``）——不能复用 Java 侧的
宽泛正则：README「与后端 3869 例形成断层」这一行同时含「前端」与「例」，会被宽泛文法
当成前端声称而误报。前端文法要求限定词紧贴数字（`前端测试覆盖 177 例` /
`前端已有 168 例 vitest` / `177 例 vitest`），宁可漏检也不误报。

**同一行同时含前后端两个声称时（2026-10-13 修）**
--------------------------------------------
先前命中前端文法即**整行跳过**，于是「Java 总数 + 前端例数」同处一行的写法
（ROADMAP 的「4751 单测全绿（…前端已有 292 例 vitest…）」正如此）会把同行的
Java 声称一并放过——CI 一直带 ``--frontend-json``，master 上 ROADMAP 的 Java 总数
因此长期未被校验。现改为**把前端片段从行文本里挖掉后再做 Java 核对**：
两个声称各自被校验，且 Java 的宽泛文法也不会再把前端的数抓去比 Java 实测值。

**为什么不用静态数 ``it(``**
---------------------------
静态计数给出 156（实测 177）：``test/flightCommands.test.jsx`` 与
``test/singleSourceOfTruth.test.js`` 里有用例在循环里生成（5 / 12 / 7 三处），
静态文本数与运行时数天然不等。用 156 当基准会把**正确的**文档判成错——
比漏检更糟，所以取 vitest 自己的报告。

**用法**
------
    python scripts/check-test-count-docs.py                    # 用本地已跑出的 surefire 产物
    python scripts/check-test-count-docs.py --root F:/repo     # 指定仓库根
    python scripts/check-test-count-docs.py --print-actual     # 只打印实测数，不校验
    python scripts/check-test-count-docs.py --reports-root D   # 从 D/<module>/TEST-*.xml 汇总
    python scripts/check-test-count-docs.py --frontend-json gcs-web/vitest-report.json

``--reports-root`` 供 CI 使用：各模块 job 把 surefire 报告按模块名上传为 artifact，
汇总 job 下载后用本模式统计，从而**复用 java job 已经跑过的那次测试**，不必为门禁
再跑一遍全 reactor（否则同一批用例在 CI 里要跑两遍）。

``--frontend-json`` 同理复用 frontend job 已经跑过的那次 vitest（``npm run test:ci``）。

退出码：0=一致，1=存在不一致或找不到产物。
"""
import argparse
import io
import json
import os
import re
import shutil
import sys
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

# 当前口径文档：这些文件里的单测数是对外声称，必须与实测一致。
# 注意这里刻意不含 CHANGELOG.md——它是历史记录，改写等于篡改。
# 组件覆盖声称的文法：「N 个 `.jsx` 组件里 M 个零测试」。
# 刻意要求反引号包住 `.jsx`：README 里就是这么写的，多一个锚点少一类误匹配。
COMPONENT_CLAIM = re.compile(
    r'(\d+)\s*个\s*`\.jsx`\s*组件里\s*\*\*(\d+)\s*个零测试\*\*')

CURRENT_DOCS = [
    'README.md',
    'ROADMAP.md',
    'docs/whitepaper.md',
    'docs/sales-pitch-deck.md',
    'docs/pricing-strategy.md',
    'docs/demo-scenarios.md',
    'docs/customer-onboarding-guide.md',
    'docs/commercialization-plan.md',
    'docs/competitive-analysis.md',
    'docs/low-altitude-economy-demand-research.md',
    # 2026-10-05 补入：一页纸产品介绍是对外第一手材料，此前游离在门禁之外，
    # 其中的「4,239 个后端单测」既不被核对、也无信号会因测试增长而变红。
    'docs/product-brief.md',
]

# 参与统计的模块。与根 pom 的 <modules> 一致；漏一个会让总数偏小，
# 从而把文档里的正确数字判成错——比反过来更难排查，所以显式列出并在 CI 模式下断言齐全。
EXPECTED_MODULES = [
    'mavlink-core',
    'orchestration-core',
    'drone-sim',
    'cloud-backend',
    'link-sim',
    'sdk-java',
    'regulator-sim',
]

# 形如 "3230 单测" / "3869 个测试" / "共 3988 例" 的数字声称。
# 数字部分统一用 ``_NUM`` 片段容忍千分位逗号：``4,239`` 与 ``4239`` 必须等价，
# 否则 \d{3,5} 只会截到 ``239`` 并当成合法声称值，产生**误报**（2026-10-05 修）。
_NUM = r'(\d{1,3}(?:[,\uFF0C]\d{3})+|\d{3,5})'
# 「数量词 + 可选限定词 + 单测」：容忍 "4,239 个后端单测" / "4239 个单测" 两种写法。
# 早先写成 ``_NUM\s*(?:条|个)?\s*单测``，要求「个」与「单测」相邻，于是
# product-brief.md 的「4,239 个后端单测」整句逃检（2026-10-05 修）。
CLAIM_PATTERNS = [
    re.compile(_NUM + r'\s*(?:条|个)?\s*(?:[\u4e00-\u9fa5]{0,6})?单测'),
    re.compile(_NUM + r'\s*(?:条|个)?\s*(?:单元测试|测试用例)'),
    re.compile(r'(?:测试|单测)(?:用例)?\s*(?:共|计|总计)?\s*[:：]?\s*' + _NUM),
    # 英文口径，形如 "4234 tests" / "4239 unit tests"。
    # 必要：demo-scenarios.md 与 sales-pitch-deck.md 曾用英文写总测数，
    # 因不含「单测/测试用例」中文关键词而被整段漏检（2026-10-05 修复）。
    re.compile(_NUM + r'\s*(?:unit\s+)?tests?\b', re.IGNORECASE),
]

# 前端用例数声称（2026-10-06）。**刻意比 Java 侧窄得多**。
#
# 为什么不复用 CLAIM_PATTERNS：README「与后端 3869 例形成断层」这一行同时含
# 「前端」与「例」，按 Java 侧的宽泛文法会被当成前端声称，而实测是 177 →
# 把一句正确的表述判成错。误报比漏检更贵（门禁一旦有噪声就会被整体忽略）。
#
# 因此要求限定词与数字**相邻**：
#   前端测试覆盖 177 例 / 前端已有 168 例 vitest / 177 例 vitest
# 宁可漏检（新增文档请照此写法），不可误报。
FRONTEND_CLAIM_PATTERNS = [
    re.compile(r'前端\s*(?:测试)?\s*(?:覆盖|已有|共|计|共计)?\s*[:：]?\s*' + _NUM + r'\s*例'),
    re.compile(_NUM + r'\s*例\s*(?:的\s*)?vitest', re.IGNORECASE),
    re.compile(_NUM + r'\s*front-?end\s+tests?', re.IGNORECASE),
]


def _parse_count(text):
    """把 ``4,239`` / ``4239`` / ``4，239`` 统一解析成整数。"""
    return int(re.sub(r'[,\uFF0C]', '', text))

# 表格行里表示"全仓合计"的首列写法
TOTAL_LABELS = {'总计', '合计', '共计', '总数'}

# 章节级豁免：这些章节标题下的全部内容视为**历史台账**，与 CHANGELOG 同性质，
# 其中的测数是"当时那一刻"的快照，不参与当前口径校验。
#
# 为什么需要它：commercialization-plan.md 的「六、代码审查修复记录」逐 commit 记录
# 每一轮修复后的测数（1692 → 1934 → 3266），这些值在当时都是真的。若强行改成今天
# 的数字，那张「更新前 → 更新后」的对比表就变成了假话。逐行追述标记覆盖不到这种
# 形态（"测试验证"行本身不含 commit 字样，commit 在上一行），故按章节整体豁免。
RETROSPECTIVE_SECTIONS = {
    'docs/commercialization-plan.md': ('六、代码审查修复记录',),
}

# Markdown 章节标题（## / ### ...），用于划定章节级豁免范围
_HEADING = re.compile(r'^#{2,6}\s+(.*\S)\s*$')

# 追述标记：命中即认为该行在引述一个已被取代的历史值，不参与校验。
RETROSPECTIVE = ('此前', '原先', '曾经', '曾写', '已过期', '旧值', '改前', '修正前',
                 # 「更新前 / 更新后」对比表列头：整表记的是历史演进，不是当前口径。
                 '更新前', '更新后',
                 # 「测试验证：... (commit abc1234)」型历史记录。
                 # commercialization-plan.md 的章节按 commit 记录每一轮修复后的测数，
                 # 那些数字**在当时是对的**，改成今天的值是篡改历史（2026-10-05 修）。
                 'commit ')

# 行级豁免标记（G-3 修，2026-10-26）：追述豁免整体从「行」下沉到「数字所在片段」，
# 唯独 ``commit `` 保留行级——「测试验证：3230（commit abc1234）」的追述证据在数字
# **之后**的括号里，与数字分属不同片段，按片段判会把真历史记录误伤成红。
# 其余标记见 ``RETROSPECTIVE``，只豁免同片段的数字（``_retro_span``）。
RETROSPECTIVE_LINE = ('commit ',)

# 片段边界：表格竖线（单元格）、中英文标点、破折号。追述标记与数字被这些隔开时，
# 说明标记修饰的不是这个数字——「5222 单测全绿（此前为 3230 单测）」里
# 「（」一隔，5222 就必须照常核对，3230 仍豁免。
_SEGMENT_BOUNDARY = re.compile(r'[|，。；：、！？,;:!?()\[\]（）【】“”‘’\'"\-—]')

# 表格单元格里剥掉 Markdown 强调/代码标记
_CELL_NOISE = re.compile(r'[*`\s]')

# 表头出现这些词，才认为这是一张"测试数"表。
# 必要：仓库里还有端口表（| 服务 | 端口 | 8080 |）与人天表（| **合计** | **31** |），
# 早先只按"首列是模块名 + 第二列是数字"判定，把 8080/14540/31 全当成了单测数误报。
_CELL_SEP = re.compile(r'^:?-{2,}:?$')
TEST_HEADER_HINT = ('单测', '测试数', '单元测试', '测试用例', '用例数')


def _read_suite(path):
    """解析一份 surefire XML，返回 (用例数, 失败, 错误, 跳过) 或 None。"""
    try:
        suite = ET.parse(path).getroot()
    except ET.ParseError:
        return None
    return (int(suite.get('tests', 0)),
            int(suite.get('failures', 0)),
            int(suite.get('errors', 0)),
            int(suite.get('skipped', 0)))


def _suite_class(fn):
    """从 ``TEST-<fqcn>.xml`` 取测试类全名；``$Nested`` 归到宿主类（surefire 为每个
    嵌套类各写一份报告，但源文件只有宿主类那一份）。"""
    name = fn[len('TEST-'):-len('.xml')]
    return name.split('$')[0]


# surefire 3.x 的默认 include（本仓未在 pom 里配自定义 include）：
#   **/Test*.java / **/*Test.java / **/*Tests.java / **/*TestCase.java
# 不匹配的类 `mvn test` 根本不跑；target/surefire-reports 里若躺着它的 XML，只可能是
# 历史上被 `-Dtest=` 显式跑过一次留下的。2026-10-12 实测：ParseAllocationBenchmark
# 就是这么让本机量到 479 而 CI（干净 checkout）是 478 的——本地门禁绿、CI 红。
# 判定规则与 surefire 保持一致，杜绝这种"说不清差 1"的平台差异。
_SUREFIRE_DEFAULT_INCLUDE = re.compile(r'(?:^Test.*|.*Tests?$|.*TestCase$)')


def _matches_surefire_default_include(fqcn):
    return _SUREFIRE_DEFAULT_INCLUDE.match(fqcn.rsplit('.', 1)[-1]) is not None


def _class_has_source(root, module, fqcn):
    """该测试类在本模块 ``src/test`` 下是否还有源文件。

    为什么必须查：**surefire 报告目录不会被清理**。`mvn test`（不带 clean）只覆盖
    本轮跑过的类，早已改名/删除的类留下的旧 XML 会一直被算进总数。实测踩坑：
    2026-10-06 某轮临时探针用例 `io.aerofleet.sim.PortReleaseProbeTest` 验后删除，
    类不在了、XML 还在，本地量到 drone-sim=1392 而 CI（干净 checkout）是 1391——
    门禁本身不会因此变红，反而是"把带病的数字写进对外文档"这条路径被打开了。
    """
    rel = fqcn.replace('.', os.sep) + '.java'
    expected = os.path.join(root, module, 'src', 'test', 'java', rel)
    if os.path.isfile(expected):
        return True
    # 兜底：类可能写在同名之外的文件里（Java 允许包级私有类文件名不同）。
    # **必须匹配类型声明，不能裸匹配类名**——2026-10-13 实测教训：link-sim 删掉
    # MultiHopRelayTest 后，MeshRelayTest 的注释里留了一句"（MultiHopRelayTest，11 例）"，
    # 裸匹配因此把一份陈旧报告判成"类还在"，本地量出 118、CI 干净树量出 107，
    # 本地门禁虚报"全部一致"。
    probe = fqcn.split('.')[-1]
    declaration = re.compile(
        r'\b(?:class|interface|enum|record)\s+' + re.escape(probe) + r'\b')
    test_dir = os.path.join(root, module, 'src', 'test', 'java')
    if not os.path.isdir(test_dir):
        return True  # 拿不到源码树时不判陈旧——宁可少报，不可误杀
    for dirpath, _dirnames, filenames in os.walk(test_dir):
        for f in filenames:
            if f.endswith('.java'):
                try:
                    with open(os.path.join(dirpath, f), 'r', encoding='utf-8',
                              errors='ignore') as fh:
                        if declaration.search(fh.read()):
                            return True
                except OSError:
                    continue
    return False


def measure_actual(root, reports_root=None):
    """汇总 surefire 报告。

    返回 (总数, 失败, 错误, 跳过, 文件数, 每模块计数, 缺失模块, 陈旧报告列表)。

    - 默认模式：递归扫 ``*/target/surefire-reports/TEST-*.xml``，模块名由相对路径推出。
    - ``reports_root`` 模式：只扫 ``<reports_root>/<module>/TEST-*.xml``，模块名取目录名。
      这是 CI 汇总模式，artifact 下载到哪个模块目录就算哪个模块。
    - 两种模式都剔除「类已不存在于 src/test」的陈旧报告（见 ``_class_has_source``），
      并把剔除项回传给调用方打印——剔除必须可见，静默剔除等于换了个方式的错数。
    """
    total = 0
    failures = errors = skipped = 0
    files = 0
    per_module = {}
    stale = []

    def absorb(module, path):
        nonlocal total, failures, errors, skipped, files
        fqcn = _suite_class(os.path.basename(path))
        if not _class_has_source(root, module, fqcn):
            stale.append('%s: %s' % (module, os.path.basename(path)))
            return
        if not _matches_surefire_default_include(fqcn):
            stale.append('%s: %s（surefire 默认 include 不匹配，本轮不会跑，XML 是历史遗留）'
                         % (module, os.path.basename(path)))
            return
        got = _read_suite(path)
        if got is None:
            return
        n, f, e, s = got
        total += n
        failures += f
        errors += e
        skipped += s
        per_module[module] = per_module.get(module, 0) + n
        files += 1

    if reports_root:
        for module in sorted(os.listdir(reports_root)):
            mdir = os.path.join(reports_root, module)
            if not os.path.isdir(mdir):
                continue
            for fn in os.listdir(mdir):
                if fn.startswith('TEST-') and fn.endswith('.xml'):
                    absorb(module, os.path.join(mdir, fn))
    else:
        for dirpath, _dirnames, filenames in os.walk(root):
            if 'surefire-reports' not in dirpath.replace('\\', '/'):
                continue
            rel = os.path.relpath(dirpath, root).replace('\\', '/')
            module = rel.split('/target/')[0] if '/target/' in rel else os.path.basename(dirpath)
            for fn in filenames:
                if fn.startswith('TEST-') and fn.endswith('.xml'):
                    absorb(module, os.path.join(dirpath, fn))

    missing = [m for m in EXPECTED_MODULES if m not in per_module]
    return total, failures, errors, skipped, files, per_module, missing, stale


def _is_retrospective(line):
    return any(marker in line for marker in RETROSPECTIVE)


def _retro_line(line):
    """整行按历史台账豁免（G-3 修后仅剩 ``commit `` 引用行走这条）。"""
    return any(marker in line for marker in RETROSPECTIVE_LINE)


def _retro_span(text, start, end):
    """数字声称区间 [start, end) 是否落在追述片段内（G-3 修，2026-10-26）。

    片段 = 数字两侧各扩到最近的 ``_SEGMENT_BOUNDARY``。行内**别处**的追述词
    不再连带豁免本数字——行级豁免曾放过「当前口径数字 + 同行历史叙述」，
    偏低的历史值两次独立复现一路绿灯进 master（GAPS G-3）。
    """
    a = start
    while a > 0 and not _SEGMENT_BOUNDARY.match(text[a - 1]):
        a -= 1
    b = end
    while b < len(text) and not _SEGMENT_BOUNDARY.match(text[b]):
        b += 1
    return _is_retrospective(text[a:b])


def retrospective_section_lines(lines, rel):
    """返回属于「历史台账章节」的行号集合（1 基），见 RETROSPECTIVE_SECTIONS。

    规则：命中标题前缀后，直到**同级或更高级**的标题为止，整段豁免。
    例：豁免「## 六、...」后，其下所有 ### / #### 子节一并豁免，
    直到下一个「## 」为止。
    """
    prefixes = RETROSPECTIVE_SECTIONS.get(rel)
    if not prefixes:
        return set()
    exempt = set()
    active_level = None
    for lineno, line in enumerate(lines, 1):
        m = _HEADING.match(line)
        if m:
            level = len(line) - len(line.lstrip('#'))
            title = m.group(1)
            if active_level is not None and level <= active_level:
                active_level = None          # 同级或更高级标题 → 豁免段结束
            if any(title.startswith(p) or p in title for p in prefixes):
                active_level = level
        if active_level is not None:
            exempt.add(lineno)
    return exempt


def test_table_rows(lines):
    """找出所有「测试数」表的**数据行**行号集合。

    判定依据是表头含单测/测试数/用例数等词，而不是"看起来像数字"——
    后者会把端口表和人天表一起吞进来。表结构按 GFM：表头行 + 分隔行（`|---|---|`）
    + 数据行。
    返回的是 **1 基**行号，与 ``enumerate(lines, 1)`` 对齐——早先误用 0 基索引，
    整张表因此一条都没命中（表现为"README 主测试表漏检"）。
    """
    rows = set()
    i = 0
    n = len(lines)
    while i < n:
        if not lines[i].lstrip().startswith('|'):
            i += 1
            continue
        j = i
        while j < n and lines[j].lstrip().startswith('|'):
            j += 1
        block = list(range(i, j))
        if len(block) >= 3 and _is_separator(lines[block[1]]):
            if any(h in lines[block[0]] for h in TEST_HEADER_HINT):
                rows.update(k + 1 for k in block[2:])   # block[1] 是分隔行
        i = j
    return rows


def _is_separator(line):
    # 先整行 strip 掉换行符：否则 '|---|---|\\n' 切分后会多出一个空单元格
    # （'---'、'---'、''），空串过不了 _CELL_SEP，整张表被判为非表格。
    cells = [c.strip() for c in line.strip().strip('|').split('|') if c.strip()]
    return bool(cells) and all(_CELL_SEP.match(c) for c in cells)


def row_claim(line, per_module):
    """从「测试数」表的数据行取 (作用域, 声称值, 是否精确)。

    两种作用域：

    - ``| `mavlink-core` | 449 |``      首列是已知模块名 → 该模块
    - ``| **总计** | **3994** |``         首列是合计字样 → 全仓

    第二列必须**以整数开头**（允许后跟「全绿/PASS/个/例」等说明文字），否则不是测试数。
    以 README 第 27 行为例，第二列是「纯 Java 17」而非数字，会被正确忽略——
    那一行的数字由 CLAIM_PATTERNS 文本路径负责。

    历史坑（2026-10-05 修）：早先要求第二列 ``strip`` 后**完全是数字**，于是
    ``| **单元测试** | 4234 全绿 |`` 这类「数字 + 说明」的写法整行逃检，
    销售材料里的 4234 因此长期未被门禁抓到。现改为「正则抓取前导整数」。

    ``~1823`` 这类近似值返回 exact=False：门禁无法核对它，也无法让它随测试增长
    自动过期，所以调用方应当判红并要求写准数，而不是默默放过。
    """
    stripped = line.lstrip()
    if not stripped.startswith('|'):
        return None
    cells = stripped.split('|')
    if len(cells) < 3:
        return None
    name = _CELL_NOISE.sub('', cells[1])
    raw = _CELL_NOISE.sub('', cells[2])
    if not name:
        return None
    exact = True
    if raw.startswith('~'):
        exact, raw = False, raw[1:]
    # 抓取前导整数（容忍千分位逗号与其后紧跟的说明文字「全绿」「PASS」「个」等）
    m = re.match(r'(\d{1,3}(?:[,\uFF0C]\d{3})+|\d+)', raw)
    if not m:
        return None
    value = _parse_count(m.group(1))
    # 常识过滤：单测数不会小到 2 位数；防把「第 3 阶段」之类误当测试数。
    # **但不套在已知模块名上**：2026-10-12 发现该过滤让 regulator-sim 的 19（实为 34）
    # 在 README 测试表里永久隐身——首列已是模块名 + 第二列是前导整数，误判空间本就
    # 远小于自由文本，为小模块开口子的代价（docs 表格和实测永远对不上）比误报大。
    if name in per_module:
        return name, value, exact
    if value < 100:
        return None
    if name in TOTAL_LABELS:
        return '__total__', value, exact
    return None


def scope_of(line, per_module):
    """判断文本声称是「全仓总数」还是「某模块」。

    形如 ``| `mavlink-core` | ... | **449 个单测** |`` 的表格行，首列是模块名，
    其数字是该模块的用例数；其余按全仓总数核对。
    """
    if line.lstrip().startswith('|'):
        first_cell = line.split('|')[1] if '|' in line else ''
        name = _CELL_NOISE.sub('', first_cell)
        if name in per_module:
            return name
    return None


def measure_frontend(report_path):
    """从 vitest JSON 报告取实测前端用例数。

    返回 ``(总数, 通过数, 失败数)``；报告不存在或字段缺失时抛 ``FileNotFoundError``
    / ``ValueError``，由调用方决定是红还是跳过。

    刻意**不**接受"没给 --frontend-json 就当 0"：那等于把「没跑前端测试」与
    「前端零用例」混为一谈，而后者不可能（test/ 与 src/ 下都有测试文件）。
    """
    if not os.path.exists(report_path):
        raise FileNotFoundError(report_path)
    with open(report_path, encoding='utf-8') as fh:
        data = json.load(fh)
    for key in ('numTotalTests', 'numPassedTests', 'numFailedTests'):
        if key not in data:
            raise ValueError('vitest 报告缺少字段 %s（不是 vitest json reporter 的产物？）' % key)
    return data['numTotalTests'], data['numPassedTests'], data['numFailedTests']


def measure_components(root):
    """实测 gcs-web 的组件直测覆盖。

    返回 ``(组件总数, 有直测数, 零测试数)``。口径（写死在这里，免得各说各话）：

    - **组件** = `gcs-web/src/**/*.jsx` 里导出的、被测试 import 过的那些；
      更简单也更稳的口径是「src 下所有 .jsx 文件数」——把 `App.jsx` / `main.jsx`
      这类入口也算进去。之所以不排除入口：排除规则本身会变成第二个要维护的真值源。
    - **有直测** = 被**任一测试文件 import 过**的组件（`from '../src/components/X.jsx'`
      或 `from '../components/X.jsx'`）。只认 import，不认文件名撞巧——一个组件
      「碰巧与某测试同名」不算覆盖，这是本条要防的假象之一。

    为什么要这个数：README 里「N 个 .jsx 组件里 M 个零测试」这句话**此前长期失真**
    （Qoder 2026-10-24 在 GAPS 第八节记过：写 49/47，实为 59/42），而计数门禁只把
    **用例数**纳入，**组件覆盖比例没有任何机器约束**，所以这类句子可以悄悄烂掉。
    """
    web = os.path.join(root, 'gcs-web')
    src = os.path.join(web, 'src')
    if not os.path.isdir(src):
        return None

    components = set()
    for dirpath, dirnames, filenames in os.walk(src):
        for fn in filenames:
            if fn.endswith('.jsx'):
                components.add(os.path.splitext(fn)[0])

    test_files = []
    for base in (os.path.join(web, 'test'), src):
        for dirpath, dirnames, filenames in os.walk(base):
            for fn in filenames:
                if fn.endswith('.test.js') or fn.endswith('.test.jsx'):
                    test_files.append(os.path.join(dirpath, fn))

    tested = set()
    imp = re.compile(r"from\s+'([^']*)'")
    for tf in test_files:
        try:
            with open(tf, encoding='utf-8', errors='ignore') as fh:
                text = fh.read()
        except OSError:
            continue
        for m in imp.finditer(text):
            target = os.path.basename(m.group(1))
            name = os.path.splitext(target)[0]
            if name in components:
                tested.add(name)

    total = len(components)
    covered = len(tested)
    return total, covered, total - covered


def find_conflict_marks(root, docs):
    """返回 [(rel, [行号...])]，命中的文档带有未解决的 merge 冲突标记。"""
    hits = []
    for rel in docs:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            continue
        with open(path, encoding='utf-8') as fh:
            lines = fh.readlines()
        marks = [i + 1 for i, l in enumerate(lines)
                 if l.startswith('<<<<<<< ') or l.startswith('>>>>>>> ')]
        if marks:
            hits.append((rel, marks))
    return hits


def self_test():
    """离线自检：证明这道门禁的每条防线真的会红，且不会误伤干净文档。

    覆盖：干净文档不误伤 / 数字漂移判红 / 冲突标记判红 / 陈旧报告判红 /
    **同行含 Java+前端两个声称时 Java 声称仍被校验**（含"偏低值"那半）。

    没有自检的门禁 = 又一个"看起来在检查"的东西。2026-10-08 那次静默失效
    正是因为这类防护从未被证明有效过。

    夹具全部落在临时目录，不碰真实仓库。
    """
    # 用真实存在的测试类构造 surefire XML，避免自检依赖是否跑过 mvn。
    here = os.path.dirname(os.path.abspath(__file__))
    repo = os.path.dirname(here)
    docs = ['README.md']
    ok = True

    def build(case_doc, each=1):
        tmp = tempfile.mkdtemp(prefix='countgate-selftest-')
        reports = os.path.join(tmp, 'reports')
        # 每个模块各 ``each`` 例：满足"缺模块即红"的前置条件，
        # 这样自检走的是与 CI 完全同一条代码路径，而不是旁路。
        for m in EXPECTED_MODULES:
            pkg = os.path.join(reports, m)
            os.makedirs(pkg)
            xml = (
                '<?xml version="1.0" encoding="UTF-8"?>\n'
                '<testsuite name="%s" tests="%d" failures="0" errors="0" skipped="0">\n'
                '  <testcase name="ok" classname="%s.DemoTest"/>\n'
                '</testsuite>\n'
            ) % (m, each, m)
            with open(os.path.join(pkg, 'TEST-%s.DemoTest.xml' % m),
                      'w', encoding='utf-8') as fh:
                fh.write(xml)
        with open(os.path.join(tmp, 'README.md'), 'w', encoding='utf-8') as fh:
            fh.write(case_doc)
        # 前端夹具：**每个测试用例都写一份**，供"Java 与前端声称同行"的用例
        # 走 --frontend-json 那条真实路径（不带它就绕过了被测分支）。
        # 前端数刻意取 292——与真实 ROADMAP 那行一致；注意 _NUM 要求 3-5 位数字，
        # 用一个一位数写夹具会让前端文法根本不命中、用例变成空跑（实测教训）。
        with open(os.path.join(tmp, 'vitest.json'), 'w', encoding='utf-8') as fh:
            json.dump({'numTotalTests': 292, 'numPassedTests': 292, 'numFailedTests': 0}, fh)
        return tmp, reports

    def run(tmp, reports, fe=None):
        # 夹具**故意**造红，stderr 会刷屏。静默掉，让自检结论一眼可读；
        # 只留每个用例自己的 ok/失败说明。
        rc, _out = run_loud(tmp, reports, fe)
        return rc

    def run_loud(tmp, reports, fe=None):
        # 与 run() 同一条路径，但把 stdout 留着——有些结论（"一处声称只点名一次"）
        # 光看退出码判不出来，必须数报告行数。
        saved_out, saved_err = sys.stdout, sys.stderr
        cap = io.StringIO()
        sys.stdout, sys.stderr = cap, io.StringIO()
        try:
            rc = _run(tmp, reports, fe)
        finally:
            sys.stdout, sys.stderr = saved_out, saved_err
        return rc, cap.getvalue()

    def clean_table(rows_total):
        body = ['# Demo', '', '| 模块 | 单测数 |', '|---|---|']
        for m in EXPECTED_MODULES:
            body.append('| `%s` | 1 |' % m)
        body.append('| **总计** | **%d** |' % rows_total)
        return '\n'.join(body) + '\n'

    # 干净文档：不得误伤（总计 = 模块数）
    tmp, reports = build(clean_table(len(EXPECTED_MODULES)))
    try:
        rc = run(tmp, reports)
        if rc != 0:
            print('自检失败：干净文档被判红（rc=%s）——新检查存在误伤' % rc)
            ok = False
        else:
            print('  ✓ 干净文档不被误伤')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # 数字真错时也必须判红（防止"冲突检查"把数字校验顶掉）
    tmp, reports = build(clean_table(999))
    try:
        rc = run(tmp, reports)
        if rc == 0:
            print('自检失败：总计数字写错却判绿——数字校验被架空')
            ok = False
        else:
            print('  ✓ 数字漂移仍被判红（未被新检查顶掉）')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # 带冲突标记、且冲突块正好吞掉计数表：必须判红
    # 这一条就是 2026-10-08 事故的复现——表在冲突块里，旧版门禁会"全部一致"。
    dirty = ('# Demo\n\n<<<<<<< HEAD\n'
             + clean_table(999).replace('# Demo\n\n', '')
             + '=======\n'
             + clean_table(888).replace('# Demo\n\n', '')
             + '>>>>>>> origin/master\n')
    tmp, reports = build(dirty)
    try:
        rc = run(tmp, reports)
        if rc == 0:
            print('自检失败：带冲突标记的文档被判绿——'
                  '这正是 2026-10-08 事故的形态，门禁又变哑了')
            ok = False
        else:
            print('  ✓ 冲突标记（吞掉计数表）被判红')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # 类已被删除、但别的测试文件的**注释**里提到了它的名字：陈旧报告必须被认出。
    # 2026-10-13 实测教训：link-sim 删掉 MultiHopRelayTest 后，MeshRelayTest 的注释
    # 里留了一句"（MultiHopRelayTest，11 例）"，旧版按裸类名探测把陈旧报告判成
    # "类还在"，本地量出 118、CI 干净树量出 107——本地门禁虚报一致。
    gone = 'GoneTest'
    tmp, reports = build('# Demo\n\n' + clean_table(1))
    try:
        legacy = os.path.join(tmp, 'demo', 'src', 'test', 'java')
        os.makedirs(legacy, exist_ok=True)
        os.makedirs(os.path.join(reports, 'demo'), exist_ok=True)
        note = ('class KeptTest {\n'
                '  // ' + gone + '（11 例）全绿，而它在真实帧上根本不可能工作\n'
                '}\n')
        with open(os.path.join(legacy, 'KeptTest.java'), 'w', encoding='utf-8') as fh:
            fh.write(note)
        xml = ('<testsuite name="demo.GoneTest" tests="11" '
               'failures="0" errors="0" skipped="0"/>\n')
        with open(os.path.join(reports, 'demo', 'TEST-demo.GoneTest.xml'),
                  'w', encoding='utf-8') as fh:
            fh.write(xml)
        stale = measure_actual(tmp, reports)[7]
        if not any(gone in x for x in stale):
            print('自检失败：注释里提到类名就被当成"类还在"——'
                  '陈旧报告会重新污染本地计数')
            ok = False
        else:
            print('  ✓ 注释提及已删类名 → 判陈旧（不许当类还在）')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # 同一行同时含「Java 声称 + 前端声称」时，Java 声称仍必须被校验。
    # 2026-10-13 实测缺陷：旧版命中前端文法即整行 `continue`，同行的 Java 声称被
    # 静默跳过——CI 一直带 --frontend-json，master 上 ROADMAP 的 Java 总数因此
    # 长期未被校验（那行是「4751 单测全绿（…前端已有 292 例 vitest…）」）。
    # 夹具：6 个模块各 100 例（实测 600），文档把总数写成 9999（偏高）。
    mixed = '# Demo\n\n9999 单测全绿（前端已有 292 例 vitest）\n'
    tmp, reports = build(mixed, each=100)
    try:
        rc = run(tmp, reports, os.path.join(tmp, 'vitest.json'))
        if rc == 0:
            print('自检失败：Java 声称与前端声称同行时被跳过——混合行重新变成盲区')
            ok = False
        else:
            print('  ✓ 混合行里的 Java 声称仍被校验（不被前端匹配顶掉）')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # 反向（也是 G-3 点名要覆盖的一半）：混合行里 Java 声称**偏低**同样必须判红。
    # 偏低的数不会让人刺眼，是最容易被放过的形态。
    mixed_low = '# Demo\n\n500 单测全绿（前端已有 292 例 vitest）\n'
    tmp, reports = build(mixed_low, each=100)
    try:
        rc = run(tmp, reports, os.path.join(tmp, 'vitest.json'))
        if rc == 0:
            print('自检失败：混合行里的 Java 声称偏低却被放过——「偏低值更危险」这半没覆盖')
            ok = False
        else:
            print('  ✓ 混合行里的 Java 声称偏低也判红')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # 前端声称去重（2026-10-16 实测缺陷）：`前端已有 300 例 vitest` 这一处声称会被
    # 「前端…N 例」和「N 例 vitest」两条文法各命中一次（区间重叠），旧版逐 pattern 追加
    # ⇒ 同一行点名 2 次、"不一致 N 处"虚高一倍，且按报告逐行替换的工具第二次必然失配。
    fe_overlap = '# Demo\n\n前端已有 300 例 vitest\n'
    tmp, reports = build(fe_overlap)
    try:
        rc, out = run_loud(tmp, reports, os.path.join(tmp, 'vitest.json'))
        n = out.count('[前端] 声称')
        if rc == 0:
            print('自检失败：前端声称与实测不符却被放过')
            ok = False
        elif n != 1:
            print('自检失败：一处前端声称被点名 %d 次（应为 1）——'
                  '重叠区间的两条文法没去重，"不一致 N 处"会虚高' % n)
            ok = False
        else:
            print('  ✓ 重叠命中的前端声称只点名一次')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # 反向：去重绝不能把**两处独立声称**并成一处，否则其中一处漂移就永久逃检。
    fe_two = '# Demo\n\n前端已有 300 例，另有 400 例 vitest\n'
    tmp, reports = build(fe_two)
    try:
        rc, out = run_loud(tmp, reports, os.path.join(tmp, 'vitest.json'))
        n = out.count('[前端] 声称')
        if n != 2:
            print('自检失败：同行两处独立前端声称只报出 %d 处（应为 2）——'
                  '去重过头，会把第二处声称永久藏掉' % n)
            ok = False
        else:
            print('  ✓ 两处独立前端声称各报一次（去重没有过头）')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # 追述豁免的粒度（G-3，2026-10-26 修）：标记只豁免**同片段**的数字，
    # 行内别处的追述词不再连带豁免当前口径的数字。
    # 形态来自 GAPS G-3 两次独立复现：行级豁免时行内任何位置有「此前/旧值」，
    # 整行连同当前口径的数字一起逃检，偏低的历史值一路绿灯进 master。
    # ① 当前声称 + 同行异片段追述词 ⇒ 仍判红（偏高形态）
    retro_hi = '# Demo\n\n9999 单测全绿（此前为 111 单测）\n'
    tmp, reports = build(retro_hi, each=100)
    try:
        rc, out = run_loud(tmp, reports)
        if rc == 0:
            print('自检失败：同行异片段的追述词把当前声称也豁免了（偏高形态）——'
                  'G-3 的洞没堵上')
            ok = False
        else:
            print('  ✓ 追述词在同行另一片段：当前声称（偏高）仍判红')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    # ② 同上，偏低形态——G-3 点名要覆盖的另一半（偏低值不刺眼，最易被放过）
    retro_low = '# Demo\n\n111 单测全绿（此前为 9999 单测）\n'
    tmp, reports = build(retro_low, each=100)
    try:
        rc, out = run_loud(tmp, reports)
        if rc == 0:
            print('自检失败：同行异片段的追述词把偏低的当前声称也豁免了——'
                  '「偏低必红」这半没覆盖')
            ok = False
        else:
            print('  ✓ 追述词在同行另一片段：当前声称（偏低）也判红')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    # ③ 追述词与数字同片段 ⇒ 仍豁免（真历史叙述不误伤）
    retro_ok = '# Demo\n\n旧值 111 单测（已过期两年多）\n'
    tmp, reports = build(retro_ok, each=100)
    try:
        rc = run(tmp, reports)
        if rc != 0:
            print('自检失败：真历史叙述（追述词与数字同片段）被误伤判红')
            ok = False
        else:
            print('  ✓ 追述词与数字同片段：仍豁免（不误伤历史叙述）')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    # ④ 表格历史台账：数字格自带「旧值」标记 ⇒ 整格豁免；首列标签带标记同理
    retro_tbl = '# Demo\n\n| 模块 | 单测数 |\n|---|---|\n| **总计** | 999（旧值） |\n'
    tmp, reports = build(retro_tbl)
    try:
        rc = run(tmp, reports)
        if rc != 0:
            print('自检失败：表格数字格自带的「旧值」标记没豁免该格声称')
            ok = False
        else:
            print('  ✓ 表格数字格自带追述标记：该格声称豁免')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    # ⑤ 含 commit 引用的行 ⇒ 整行豁免（追述证据在数字之后的括号里，行级保留）
    retro_commit = '# Demo\n\n111 个测试用例全绿（commit abc1234）\n'
    tmp, reports = build(retro_commit, each=100)
    try:
        rc = run(tmp, reports)
        if rc != 0:
            print('自检失败：commit 引用行被误伤判红——那是历史记录，不是当前声称')
            ok = False
        else:
            print('  ✓ commit 引用行整行豁免（历史记录不误伤）')
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    print('自检%s' % ('通过' if ok else '未通过'))
    if component_selftest() != 0:
        ok = False
    if staleness_selftest() != 0:
        ok = False
    print('总体%s' % ('通过' if ok else '未通过'))
    return 0 if ok else 1


def staleness_selftest():
    u"""\u8bc1\u660e\u300c\u6574\u6279\u4ea7\u7269\u6bd4\u6e90\u7801\u65e7\u300d\u8fd9\u6761\u63d0\u793a\u771f\u7684\u4f1a\u5728\u8be5\u54cd\u7684\u65f6\u5019\u54cd\uff0c\u4e14\u4e0d\u8bef\u62a5\u3002

    \u4e3a\u4ec0\u4e48\u5355\u72ec\u4e00\u4e2a\u51fd\u6570\uff1a\u8981**\u63a7\u5236 mtime**
    \uff08\u4e00\u4efd\u62a5\u544a\u9020\u65e7\u3001\u4e00\u4efd\u9020\u65b0\uff09\uff0c\u585e\u8fdb self_test \u7684\u6784\u4ef6\u51fd\u6570\u4f1a\u628a\u5939\u5177\u64fe\u6210
    \u4e00\u9505\u7cca\u3002\u8fd9\u91cc\u81ea\u6210\u4e00\u4f53\u3002

    \u4e09\u6761\u7528\u4f8b\uff1a\u4ea7\u7269\u65e7\u5fc5\u63d0\u793a / \u4ea7\u7269\u65b0\u4e0d\u8bef\u62a5 / \u805a\u5408\u76ee\u5f55\u6a21\u5f0f\u4e0d\u63d0\u793a\u3002

    \u4e0d\u6821\u9a8c\u9000\u51fa\u7801\uff1a\u8fd9\u6761\u662f\u53ea\u8bfb\u63d0\u793a\uff0c\u523b\u610f\u4e0d\u6539\u53d8\u95e8\u7981\u627f\u91cd\u6027\u2014\u2014\u5426\u5219\u63d0\u793a\u4f1a\u53d8\u6210\u95e8\u7981\uff0c
    \u672c\u5730\u4e00\u8dd1\u5c31\u7ea2\uff0c\u7ed3\u679c\u662f\u6240\u6709\u4eba\u5b66\u4f1a\u5ffd\u7565\u5b83\u3002
    """
    ok = True
    banner = u'\u672c\u5730 surefire \u4ea7\u7269\u6574\u4f53\u6bd4\u6d4b\u8bd5\u6e90\u7801\u65e7'

    def make(xml_age, src_age):
        tmp = tempfile.mkdtemp(prefix='countgate-stale-')
        mod = os.path.join(tmp, 'm')
        os.makedirs(os.path.join(mod, 'target', 'surefire-reports'))
        os.makedirs(os.path.join(mod, 'src', 'test', 'java'))
        xml = os.path.join(mod, 'target', 'surefire-reports', 'TEST-m.DemoTest.xml')
        src = os.path.join(mod, 'src', 'test', 'java', 'DemoTest.java')
        with open(xml, 'w', encoding='utf-8') as fh:
            fh.write('<?xml version="1.0" encoding="UTF-8"?>\n'
                     '<testsuite name="m" tests="1" failures="0" errors="0" '
                     'skipped="0">\n'
                     '  <testcase name="ok" classname="m.DemoTest"/>\n'
                     '</testsuite>\n')
        with open(src, 'w', encoding='utf-8') as fh:
            fh.write('package m;\nclass DemoTest {}\n')
        with open(os.path.join(tmp, 'README.md'), 'w', encoding='utf-8') as fh:
            fh.write(u'# Demo\n\n\u65e0\u4efb\u4f55\u8ba1\u6570\u58f0\u79f0\n')
        now = time.time()
        # 先落较老的那份，避免后写的文件天然带更新 mtime 把设定盖掉
        if xml_age >= src_age:
            os.utime(src, (now - src_age, now - src_age))
            os.utime(xml, (now - xml_age, now - xml_age))
        else:
            os.utime(xml, (now - xml_age, now - xml_age))
            os.utime(src, (now - src_age, now - src_age))
        return tmp

    def run(tmp, extra):
        proc = subprocess.run(
            [sys.executable, os.path.abspath(__file__), '--root', tmp] + extra,
            capture_output=True, text=True)
        return proc.stdout + proc.stderr

    tmp = make(xml_age=2 * 86400, src_age=0)
    try:
        out = run(tmp, [])
        good = banner in out
        print('  %s \u4ea7\u7269\u6bd4\u6e90\u7801\u65e7\u65f6\u7ed9\u51fa\u63d0\u793a'
              % (u'\u2713' if good else u'\u2717'))
        if not good:
            print('    \u672a\u62ff\u5230\u63d0\u793a\uff1b\u8f93\u51fa\u5c3e\u90e8\uff1a%s'
                  % out.strip().splitlines()[-3:])
        ok &= good
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    tmp = make(xml_age=0, src_age=1 * 86400)
    try:
        out = run(tmp, [])
        leaked = banner in out
        print('  %s \u4ea7\u7269\u6bd4\u6e90\u7801\u65b0\u65f6\u4e0d\u8bef\u62a5'
              % (u'\u2713' if not leaked else u'\u2717'))
        ok &= not leaked
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    tmp = make(xml_age=2 * 86400, src_age=0)
    try:
        out = run(tmp, ['--reports-root',
                        os.path.join(tmp, 'm', 'target', 'surefire-reports')])
        leaked = banner in out
        print('  %s \u805a\u5408\u76ee\u5f55\u6a21\u5f0f\u4e0d\u63d0\u793a\uff08CI \u8def\u5f84\uff09'
              % (u'\u2713' if not leaked else u'\u2717'))
        ok &= not leaked
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    return 0 if ok else 1


def component_selftest():
    """证明「组件直测覆盖」这条新防线真的会红，且不误伤正确声称。

    为什么单独一个函数：夹具要造一个迷你 `gcs-web/`（几个 .jsx + 一份 import 了
    其中一个的测试），与 surefire 夹具是两套东西，塞进 `build()` 会把它撑成
    所有人都要读的怪物。这里自成一体，只服务这一条规则。

    三条用例：声称正确不红 / 数字漂移判红 / 完全没有声称时只警告不红。
    """
    here = os.path.dirname(os.path.abspath(__file__))
    ok = True

    def make(tmp, readme):
        web = os.path.join(tmp, 'gcs-web')
        os.makedirs(os.path.join(web, 'src'))
        os.makedirs(os.path.join(web, 'test'))
        for name in ('Alpha', 'Beta', 'Gamma'):
            with open(os.path.join(web, 'src', '%s.jsx' % name), 'w',
                      encoding='utf-8') as fh:
                fh.write('export default function %s() { return null }\n' % name)
        # 只有 Alpha 被测试 import ⇒ 实测 3 个组件 / 1 个有直测 / 2 个零测试
        with open(os.path.join(web, 'test', 'alpha.test.js'), 'w',
                  encoding='utf-8') as fh:
            fh.write("import Alpha from '../src/Alpha.jsx'\n")
        # surefire 夹具：不然后面 files==0 会提前 return，根本走不到组件校验
        reports = os.path.join(tmp, 'reports')
        for m in EXPECTED_MODULES:
            pkg = os.path.join(reports, m)
            os.makedirs(pkg)
            with open(os.path.join(pkg, 'TEST-%s.DemoTest.xml' % m),
                      'w', encoding='utf-8') as fh:
                fh.write('<?xml version="1.0" encoding="UTF-8"?>\n'
                         '<testsuite name="%s" tests="1" failures="0" errors="0"'
                         ' skipped="0"><testcase name="ok" classname="%s.DemoTest"/>'
                         '</testsuite>\n' % (m, m))
        with open(os.path.join(tmp, 'README.md'), 'w', encoding='utf-8') as fh:
            fh.write(readme)

    def run_case(name, readme, expect_red, expect_hits):
        tmp = tempfile.mkdtemp(prefix='countgate-component-')
        try:
            make(tmp, readme)
            # 用子进程再跑一遍本脚本，而不是复用 self_test() 里的 run_loud ——
            # 那个是嵌套函数，模块级拿不到；而且子进程跑的是与 CI 完全相同的入口。
            proc = subprocess.run(
                [sys.executable, os.path.abspath(__file__),
                 '--root', tmp, '--reports-root', os.path.join(tmp, 'reports')],
                capture_output=True, text=True)
            out = proc.stdout + proc.stderr
            red = proc.returncode != 0
            good = (red == expect_red)
            if expect_hits is not None and out.count('✗') != expect_hits:
                good = False
            print('  %s %s' % ('✓' if good else '✗', name))
            if not good:
                print('    期望%s，实际 rc=%d；组件相关输出：%s'
                      % ('红' if expect_red else '绿', proc.returncode,
                         [l for l in out.splitlines() if '组件' in l][:3]))
            return good
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    good = True
    # 1. 声称与实测一致 ⇒ 不红
    good &= run_case('声称正确（3 个里 2 个零测试）不判红',
                     '# Demo\n\n3 个 `.jsx` 组件里 **2 个零测试**\n',
                     expect_red=False, expect_hits=None)
    # 2. 数字漂移 ⇒ 红（这是 Qoder 记的那类失真：写小了数组、写大了零测试）
    good &= run_case('数字漂移判红（写成 5 个里 4 个零测试）',
                     '# Demo\n\n5 个 `.jsx` 组件里 **4 个零测试**\n',
                     expect_red=True, expect_hits=1)
    # 3. 没有该声称 ⇒ 只警告，不红（格式可能已变，不该把文档判死）
    good &= run_case('缺少声称只警告不判红',
                     '# Demo\n\n没有任何组件统计\n',
                     expect_red=False, expect_hits=None)
    return 0 if good else 1


def main():
    ap = argparse.ArgumentParser(description='校验文档声称的单测数与 surefire 实测一致')
    ap.add_argument('--root', default=os.path.abspath(os.path.join(os.path.dirname(__file__), '..')),
                    help='仓库根目录（默认取脚本上级目录）')
    ap.add_argument('--reports-root', default=None,
                    help='从该目录下的 <module>/TEST-*.xml 汇总（CI 聚合模式）')
    ap.add_argument('--print-actual', action='store_true', help='只打印实测数')
    ap.add_argument('--frontend-json', default=None,
                     help='vitest json 报告路径（gcs-web/vitest-report.json）。'
                          '给了才校验前端用例数；不给则只校验 Java 侧')
    ap.add_argument('--self-test', action='store_true',
                    help='离线自检：用临时夹具证明「冲突标记检出」真的会红，'
                         '且干净文档不会被误伤。无需任何测试产物。')
    args = ap.parse_args()

    if args.self_test:
        return self_test()

    return _run(args.root, args.reports_root, args.frontend_json, args.print_actual)


def _newest_mtime(root, rel_parts, suffix):
    """rel_parts 子树里后缀为 suffix 的文件的最大 mtime；没有则 None。"""
    base = os.path.join(root, *rel_parts)
    if not os.path.isdir(base):
        return None
    best = None
    for dirpath, _dirs, files in os.walk(base):
        for f in files:
            if not f.endswith(suffix):
                continue
            try:
                m = os.path.getmtime(os.path.join(dirpath, f))
            except OSError:
                continue
            if best is None or m > best:
                best = m
    return best


def _whole_set_stale(root):
    """整批 surefire 产物是否比它应覆盖的测试源码更旧。

    为什么必须查：``_class_has_source`` 抓的是**逐类**陈旧（某个类的源码没了、
    XML 还在）。但还有另一种更常见、也更难自己看出来的形态——**整批产物比源码旧**：
    这几轮构建跑在别处（WSL ext4 worktree、CI、别人的 worktree），本机
    ``target/surefire-reports`` 停在几天前，于是新增的测试不在报告里、旧的还在。
    此时本门禁会报一堆「声称 5553 实测 5518」，读起来像**代码或文档出了问题**，
    实际只是产物过期。

    实测踩坑两次（2026-11-02 的 #230 与 #236）：每次都先怀疑自己的计数改动错了，
    花时间才定位到「本机根本没跑过构建」。本函数把这件事变成一条明说的信号，
    并且**只提示、不改退出码**——门禁承重性与可信度判定逻辑一概不动。

    只在**默认本地模式**用：CI 走 ``--reports-root``，产物是刚下载的 artifact，
    mtime 语义完全不同，在那儿比会误报，故调用处判 ``reports_root is None``。
    """
    if not os.path.isdir(root):
        return None
    best_xml = None
    best_src = None
    for entry in sorted(os.listdir(root)):
        sub = os.path.join(root, entry)
        if not os.path.isdir(sub):
            continue
        cand = _newest_mtime(sub, ('target', 'surefire-reports'), '.xml')
        if cand and (best_xml is None or cand > best_xml):
            best_xml = cand
        for rel in (('src', 'test', 'java'), ('src',)):
            cand = _newest_mtime(sub, rel, '.java')
            if cand and (best_src is None or cand > best_src):
                best_src = cand
    # 前端源码也算「比它新就不用信 Java 侧结论」的一种来源
    cand = _newest_mtime(root, ('gcs-web', 'src'), '.jsx')
    if cand and (best_src is None or cand > best_src):
        best_src = cand
    if best_xml is None or best_src is None:
        return None
    if best_xml >= best_src:
        return None
    return best_xml, best_src


def _fmt_mtime(ts):
    import datetime
    return datetime.datetime.fromtimestamp(ts).strftime('%Y-%m-%d %H:%M')


def _run(root, reports_root=None, frontend_json=None, print_actual=False):
    (actual, failures, errors, skipped, files,
     per_module, missing, stale) = measure_actual(root, reports_root)

    if files == 0:
        if reports_root:
            print('目录下没有 TEST-*.xml：%s' % reports_root, file=sys.stderr)
        else:
            print('找不到 surefire 产物（*/target/surefire-reports/TEST-*.xml），'
                  '请先跑 mvn test', file=sys.stderr)
        return 1

    print('实测：%d 用例 / %d 失败 / %d 错误 / %d 跳过（来自 %d 个测试类）'
          % (actual, failures, errors, skipped, files))
    print('  分模块：' + '，'.join('%s=%d' % kv for kv in sorted(per_module.items())))

    # 整批陈旧信号（只读、只本地模式、不改退出码）。没有它，「本地产物过期」会被
    # 读成「代码/文档有问题」，2026-11-02 为此误判过两轮。
    whole = None if reports_root else _whole_set_stale(root)
    if whole:
        x, s = whole
        print('  ⚠️ 本地 surefire 产物整体比测试源码旧（最新报告 %s < 最新源码 %s）：'
              % (_fmt_mtime(x), _fmt_mtime(s)))
        print('     本轮新增/改动的测试不在这些报告里 ⇒ 下面的「不一致」很可能不是代码问题，'
              '而是产物过期。')
        print('     处理：重跑 mvn test 再看；或直接以 CI 的 fresh 构建为准'
              '（CI 的 Docs test-count gate 通过即代表文档口径正确）。')

    if stale:
        # 剔除必须说出来：静默剔除只是把「虚高的数」换成「看不见的剔除」。
        print('  剔除 %d 份陈旧报告（对应测试类已不在 src/test，surefire 目录不会自清）：'
              % len(stale))
        for s in stale[:10]:
            print('    - %s' % s)
        print('  （要彻底干净请跑 `mvn clean test`）')

    if missing:
        # 缺模块意味着 total 偏小，此时任何校验结论都不可信，先红。
        print('缺少模块的 surefire 报告：%s。总数偏小，校验结果不可信，先补齐。'
              % '，'.join(missing), file=sys.stderr)
        return 1

    if print_actual:
        return 0

    if failures or errors:
        print('有测试未通过，先修测试再谈文档口径', file=sys.stderr)
        return 1

    # 前端实测值（--frontend-json 才启用）。取不到就红：静默跳过等于把
    # "没跑前端测试"当成"前端用例数无需核对"，那正是本门禁要消灭的失效面。
    fe_total = fe_passed = fe_failed = None
    if frontend_json:
        try:
            fe_total, fe_passed, fe_failed = measure_frontend(frontend_json)
        except FileNotFoundError:
            print('找不到 vitest json 报告：%s（先跑 `npm run test:ci`）'
                  % frontend_json, file=sys.stderr)
            return 1
        except ValueError as e:
            print('vitest 报告无法解析：%s' % e, file=sys.stderr)
            return 1
        print('实测（前端）：%d 用例 / %d 通过 / %d 失败（来自 %s）'
              % (fe_total, fe_passed, fe_failed, frontend_json))
        if fe_failed:
            print('前端有用例未通过，先修测试再谈文档口径', file=sys.stderr)
            return 1

    print('\n校验当前口径文档：')
    bad = 0

    # ---- 组件直测覆盖（2026-10-25 新增）----
    # README 里「N 个 `.jsx` 组件里 M 个零测试」这句话此前长期失真：Qoder 在
    # GAPS 第八节记的是「写 49/47，实为 59/42」。而本门禁此前只把**用例数**纳入，
    # **组件覆盖比例没有任何机器约束**，所以这类句子可以悄悄烂掉。
    # 现在把它纳入：匹配不到只警告（格式可能已变，不误红），匹配到但数值不符即红。
    comp = measure_components(root)
    if comp is None:
        print('  （未找到 gcs-web/src，跳过组件覆盖校验）')
    else:
        c_total, c_cov, c_zero = comp
        print('实测（组件覆盖）：%d 个 .jsx 组件 / %d 个有直测 / %d 个零测试'
              % (c_total, c_cov, c_zero))
        claims_found = 0
        for rel in CURRENT_DOCS:
            path = os.path.join(root, rel)
            if not os.path.exists(path):
                continue
            with open(path, encoding='utf-8') as fh:
                for lineno, line in enumerate(fh, 1):
                    m = COMPONENT_CLAIM.search(line)
                    if not m:
                        continue
                    claims_found += 1
                    claimed_total, claimed_zero = int(m.group(1)), int(m.group(2))
                    if claimed_total != c_total or claimed_zero != c_zero:
                        print('  ✗ %s:%d 声称 %d 个 `.jsx` 组件里 %d 个零测试，'
                              '实测 %d 个里 %d 个'
                              % (rel, lineno, claimed_total, claimed_zero,
                                 c_total, c_zero))
                        bad += 1
                    else:
                        print('  ok %s:%d（%d 个里 %d 个零测试）'
                              % (rel, lineno, c_total, c_zero))
        if claims_found == 0:
            print('  ⚠ 未在任何文档找到「N 个 `.jsx` 组件里 M 个零测试」的声称'
                  '（格式可能已变、或该句被删）。本条不因此判红，'
                  '但请确认组件覆盖比例仍有人核对。')

    # ---- 结构完整性前置检查 ----
    # 2026-10-08 实测事故：master 上 README.md / ROADMAP.md 带着**误提交的 merge
    # 冲突标记**（<<<<<<< HEAD … ======= … >>>>>>> origin/master）。两份文件的
    # 测试规模表恰好都落在冲突块里，于是 test_table_rows() 认不出那些行、
    # 逐格核对被**静默跳过**，门禁输出"全部一致"——而真实情况是表已损坏、
    # 该核对的数字一个都没核。
    #
    # 这比"数字写错"更坏：它让门禁在最需要的时候变成哑的。
    # 一个只会"匹配不到就不管"的校验器不是门禁，是装饰。
    # 故先扫冲突标记：命中即红，且**明确说清后果**（哪些行没被核对）。
    conflict_docs = []
    for rel in CURRENT_DOCS:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            continue
        with open(path, encoding='utf-8') as fh:
            doc_lines = fh.readlines()
        marks = [i + 1 for i, l in enumerate(doc_lines)
                 if l.startswith('<<<<<<< ') or l.startswith('>>>>>>> ')]
        if marks:
            conflict_docs.append((rel, marks))
    if conflict_docs:
        print('\n❌ 文档里存在 merge 冲突标记，门禁已停：', file=sys.stderr)
        for rel, marks in conflict_docs:
            print('  %s：第 %s 行' % (rel, '、'.join(str(m) for m in marks[:10])),
                  file=sys.stderr)
        print('  后果：冲突块内的表格/数字无法被本门禁逐格核对，'
              '"全部一致"在此情况下毫无意义（2026-10-08 实际发生过）。'
              '\n  请先解决冲突再跑本门禁；不要用"看起来一致"当结论。', file=sys.stderr)
        return 1

    for rel in CURRENT_DOCS:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            print('  ?? %s 不存在，跳过' % rel)
            continue
        with open(path, encoding='utf-8') as fh:
            lines = fh.readlines()
        table_rows = test_table_rows(lines)
        exempt_rows = retrospective_section_lines(lines, rel)
        hits = []
        approx = []
        fe_hits = []
        skipped_retro = 0
        for lineno, line in enumerate(lines, 1):
            if lineno in exempt_rows or _retro_line(line):
                skipped_retro += 1
                continue
            # 前端声称（--frontend-json 启用时）。**先抽取，再从行文本里挖掉这些片段**，
            # 而不是"命中前端就整行 `continue`"：同一行常同时含「Java 总数 + 前端例数」
            # （ROADMAP 的「4751 单测全绿（…前端已有 292 例 vitest…）」正是这种），
            # 早先命中即跳过，同行的 Java 声称被一并放过。
            # 2026-10-13 实测后果：CI 一直带 --frontend-json，master 上 ROADMAP 的
            # Java 总数因此长期未被校验（G-2/G-3 记的"同一行两种实测值归类不同"，
            # 真变量其实是这个开关：本地探针没带 --frontend-json 才判红）。
            # 挖掉前端片段同时解决反向问题：Java 的宽泛文法不会再把前端的数抓走
            # 拿去比 Java 实测值（那会给出理由错误的红）。
            scan = line
            if fe_total is not None:
                spans = []
                matched = []      # 本行已被文法覆盖过的区间，用来判"是不是同一处声称"
                for pat in FRONTEND_CLAIM_PATTERNS:
                    for m in pat.finditer(line):
                        claimed = _parse_count(m.group(1))
                        if 1 <= claimed <= 200_000:
                            a, b = m.span()
                            # 两条前端文法常命中**同一个数**：`前端已有 292 例 vitest` 会被
                            # 「前端…N 例」和「N 例 vitest」各匹配一次，区间重叠。
                            # 那是一处声称，只能点名一次——否则「不一致 N 处」虚高一倍，
                            # 而任何"按报告逐行替换"的工具第二次替换必然找不到锚点。
                            # 刻意按**区间重叠**而不是按数值去重：同一行里两处不同位置的
                            # 独立声称（哪怕数值相同）仍是两处，不能被误并成一处。
                            if not any(a < mb and ma < b for ma, mb in matched):
                                if _retro_span(line, a, b):
                                    skipped_retro += 1
                                else:
                                    fe_hits.append((lineno, claimed, line.strip()))
                            matched.append((a, b))
                            spans.append((a, b))
                if spans:
                    chars = list(line)
                    for a, b in spans:
                        chars[a:b] = ' ' * (b - a)
                    scan = ''.join(chars)
            # 表格型模块/合计行：不要求本行出现"单测"字样（README 的测试规模表
            # 数据行是 "| `mavlink-core` | 449 |"，不带关键词——早先按关键词过滤
            # 会把整张表漏检，那正是最该被核对的地方）。
            if lineno in table_rows:
                claim = row_claim(line, per_module)
                if claim:
                    # 追述豁免（片段级，G-3）：首列标签（「更新前/改前」）带标记的行
                    # 整行都是历史台账；数字所在格自带标记的（如 `999（旧值）`）
                    # 只豁免那一格的声称。其余照常核对。
                    cells = line.lstrip().split('|')
                    label_retro = len(cells) > 2 and _is_retrospective(cells[1])
                    value_retro = len(cells) > 2 and _is_retrospective(cells[2])
                    if label_retro or value_retro:
                        skipped_retro += 1
                        continue
                    scope, claimed, exact = claim
                    expected = actual if scope == '__total__' else per_module[scope]
                    if exact:
                        hits.append((lineno, claimed, expected, scope, line.strip()))
                    else:
                        approx.append((lineno, scope, line.strip()))
                    continue
            # 散文化声称（非表格行）：需含「单测 / 测试用例 / 单元测试」或英文 tests。
            # 英文关键词是 2026-10-05 补的：demo-scenarios.md 曾写
            # "4234 tests，0 failures"，不含任何中文关键词，整行静默逃检。
            # 一律在 ``scan``（已挖掉前端片段）上匹配：既不漏 Java 声称，也不会
            # 把同行的前端例数当 Java 数去比。
            _low = scan.lower()
            if ('单测' not in scan and '测试用例' not in scan
                    and '单元测试' not in scan and 'tests' not in _low):
                continue
            scope = scope_of(line, per_module)
            expected = per_module[scope] if scope else actual
            for pat in CLAIM_PATTERNS:
                for m in pat.finditer(scan):
                    claimed = _parse_count(m.group(1))
                    if 100 <= claimed <= 200_000:      # 过滤明显不是测试数的巧合数字
                        if _retro_span(scan, m.start(1), m.end(1)):
                            # 追述片段里的数字（「此前为 3230 单测」）不参与当前口径校验。
                            skipped_retro += 1
                            continue
                        hits.append((lineno, claimed, expected, scope, line.strip()))

        note = '，跳过 %d 处追述旧值' % skipped_retro if skipped_retro else ''
        if not hits and not approx and not fe_hits:
            print('  ok %s（无单测数声称%s）' % (rel, note))
            continue
        fe_wrong = [h for h in fe_hits if h[1] != fe_total]
        bad += len(fe_wrong)
        for lineno, claimed, text in fe_wrong:
            print('  ✗ %s:%d [前端] 声称 %d，实测 %d' % (rel, lineno, claimed, fe_total))
            print('      %s' % (text[:120] + ('…' if len(text) > 120 else '')))
        bad += len(approx)
        for lineno, scope, text in approx:
            what = '全仓' if scope == '__total__' else '模块 %s' % scope
            print('  ✗ %s:%d [%s] 用了近似值 "~~N~~"，门禁无法核对也无法让它随测试增长过期，'
                  '请写准数' % (rel, lineno, what))
            print('      %s' % (text[:120] + ('…' if len(text) > 120 else '')))
        wrong = [h for h in hits if h[1] != h[2]]
        bad += len(wrong)
        for lineno, claimed, expected, scope, text in wrong:
            what = '全仓' if scope in (None, '__total__') else '模块 %s' % scope
            print('  ✗ %s:%d [%s] 声称 %d，实测 %d' % (rel, lineno, what, claimed, expected))
            print('      %s' % (text[:120] + ('…' if len(text) > 120 else '')))
        if not wrong and not approx and not fe_wrong:
            bits = []
            if hits:
                scope_desc = '/'.join(sorted({h[3] for h in hits if h[3] and h[3] != '__total__'})) or '全仓'
                bits.append('%d 处，%s' % (len(hits), scope_desc))
            if fe_hits:
                bits.append('前端 %d 处' % len(fe_hits))
            print('  ok %s（%s%s）' % (rel, '，'.join(bits), note))

    print()
    if bad:
        print('不一致 %d 处。新增测试后请同步更新上述文档，或用 '
              '`python scripts/check-test-count-docs.py --print-actual` 取实测数。' % bad,
              file=sys.stderr)
        return 1
    print('全部一致。')
    return 0


if __name__ == '__main__':
    sys.exit(main())
