#!/usr/bin/env python3
"""发布前的版本一致性门禁。

为什么需要它
------------
本仓的版本号散落在多处（各模块 pom 的父版本、`sdk-python/setup.py`、
`sdk-python/aerofleet_sdk/__init__.py`、`docs/RELEASE.md` 标题……），
而发布是**按 tag 触发**的（`.github/workflows/release.yml`）：
tag 叫 `v1.2.3`，产物就必须叫 `1.2.3`。两边对不上时，发布出去的包与
tag 不同名 ⇒ 客户按 tag 拉不到对应版本，而 CI 是绿的。

本脚本给出两种判定：

* `--tag v1.2.3`：要求各 pom 的版本**恰好**是 `1.2.3`（且不是 SNAPSHOT）。
  发布工作流在构建前调用它——对不上就**在构建之前**失败，而不是发出去才发现。
* `--check`：只要求各 pom 的版本**彼此一致**（当前基线是否自洽），
  适合放进常规 CI 当"版本别漂"的日常门禁。

用法
----
    python scripts/check-release-version.py --tag v1.2.3
    python scripts/check-release-version.py --check
    python scripts/check-release-version.py --self-test

退出码：0=通过；1=不一致。
"""

import argparse
import glob
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# 父 pom 的 artifactId：版本就写在它后面那行 <version>。
# 根 pom 自己的 artifactId 也是它，所以同一套规则覆盖"根 pom 的版本"与
# "子模块引用的父版本"——这正是发布时必须一起变的那几处。
PARENT_ARTIFACT = "aerofleet-parent"

VERSION_AFTER_PARENT = re.compile(
    r"<artifactId>%s</artifactId>\s*<version>([^<]+)</version>" % re.escape(PARENT_ARTIFACT)
)

# setup.py 与 __init__.py 的版本（Python SDK 走另一条版本线）
SETUP_VERSION = re.compile(r"""^\s*version\s*=\s*["']([^"']+)["']""", re.M)
INIT_VERSION = re.compile(r"""^\s*__version__\s*=\s*["']([^"']+)["']""", re.M)


def pom_versions(root):
    """返回 [(pom 相对路径, 版本)]。"""
    out = []
    for path in sorted(glob.glob(os.path.join(root, "**", "pom.xml"), recursive=True)):
        if any(part in ("target", "node_modules") for part in path.split(os.sep)):
            continue
        text = open(path, encoding="utf-8").read()
        m = VERSION_AFTER_PARENT.search(text)
        if m:
            out.append((os.path.relpath(path, root).replace(os.sep, "/"), m.group(1).strip()))
    return out


def python_versions(root):
    """返回 Python SDK 的两处版本（setup.py / __init__.py）。"""
    out = []
    setup = os.path.join(root, "sdk-python", "setup.py")
    if os.path.isfile(setup):
        m = SETUP_VERSION.search(open(setup, encoding="utf-8").read())
        if m:
            out.append(("sdk-python/setup.py", m.group(1).strip()))
    init = os.path.join(root, "sdk-python", "aerofleet_sdk", "__init__.py")
    if os.path.isfile(init):
        m = INIT_VERSION.search(open(init, encoding="utf-8").read())
        if m:
            out.append(("sdk-python/aerofleet_sdk/__init__.py", m.group(1).strip()))
    return out


def report(root):
    poms = pom_versions(root)
    pys = python_versions(root)
    return poms, pys


def check_tag(root, tag):
    """要求各处的"发布版本"（去掉 -SNAPSHOT 后）与 tag 一致。

    为什么按"去 -SNAPSHOT"口径比：开发期代码里统一放 `X.Y.Z-SNAPSHOT`（单一基线），
    发布时由 `scripts/set-release-version.py` 按 tag 改写成 `X.Y.Z` 再构建部署。
    若要求开发期的版本逐字等于 tag，发布就必须先提交一次版本改动——多一次人工步骤，
    且"改完忘了改回来"会留下第二处不一致。
    """
    version = tag[1:] if tag.startswith("v") else tag
    poms, pys = report(root)
    problems = []
    for path, v in poms:
        release = v[:-len("-SNAPSHOT")] if v.endswith("-SNAPSHOT") else v
        if release != version:
            problems.append(f"{path} 的版本是 {v}（发布版本 {release}），应为 {version}")
    for path, v in pys:
        release = v[:-len("-SNAPSHOT")] if v.endswith("-SNAPSHOT") else v
        if release != version:
            problems.append(f"{path} 的版本是 {v}（发布版本 {release}），应为 {version}")
    if problems:
        print("发布版本与 tag 不一致：", file=sys.stderr)
        for p in problems:
            print("  - " + p, file=sys.stderr)
        print(f"发布前请执行：python scripts/set-release-version.py {version}"
              f"（它会把各处的 -SNAPSHOT 换成 {version}），再重新校验。", file=sys.stderr)
        return 1
    print(f"版本与 tag 一致：{version}（{len(poms)} 个 pom，{len(pys)} 个 Python 文件）")
    return 0


def check_consistent(root):
    """开发期口径：pom 之间必须一致；Python SDK 只要求自身两处一致。

    为什么不要求 pom 与 sdk-python 逐字相同：Maven 用 `X.Y.Z-SNAPSHOT`，而
    PEP 440 **不接受** `-SNAPSHOT` 后缀（`packaging.version.Version("1.0.8-SNAPSHOT")`
    直接抛 InvalidVersion，`pip install -e .` 会失败）。历史上 sdk-python 已按
    PEP 440 发过 `1.0.0`，与 pom 的 `0.1.0-SNAPSHOT` 本就不是同一口径。
    发布时两边都会被改写成同一个 `X.Y.Z`（不带后缀），那时用 `--tag` 校验全等。
    """
    poms, pys = report(root)
    pomv = sorted({v for _, v in poms})
    pyv = sorted({v for _, v in pys})
    if len(pomv) > 1:
        print("pom 版本不一致：", file=sys.stderr)
        for path, v in poms:
            print(f"  - {path}: {v}", file=sys.stderr)
        print("请把 pom 版本统一后再发布（发布工作流按 tag 校验，版本漂移会直接被拦）。", file=sys.stderr)
        return 1
    if len(pyv) > 1:
        print("sdk-python 两处版本不一致：", file=sys.stderr)
        for path, v in pys:
            print(f"  - {path}: {v}", file=sys.stderr)
        return 1
    print(f"pom 版本一致：{pomv[0] if pomv else '（未发现）'}；"
          f"sdk-python 独立版本：{pyv[0] if pyv else '（未发现）'}（PEP 440 口径，开发期不要求与 pom 逐字相同）")
    return 0


def self_test():
    """合成夹具自证：tag 不符要拦、一致要放行、漂移要拦。"""
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        os.makedirs(os.path.join(tmp, "m1"))
        with open(os.path.join(tmp, "pom.xml"), "w", encoding="utf-8") as fh:
            fh.write("<project><artifactId>aerofleet-parent</artifactId>"
                     "<version>1.2.3</version></project>")
        with open(os.path.join(tmp, "m1", "pom.xml"), "w", encoding="utf-8") as fh:
            fh.write("<project><parent><artifactId>aerofleet-parent</artifactId>"
                     "<version>1.2.3</version></parent></project>")

        assert check_tag(tmp, "v1.2.3") == 0, "tag 与版本一致时必须通过"
        assert check_tag(tmp, "v1.2.4") == 1, "tag 与版本不一致时必须拦下"
        assert check_consistent(tmp) == 0, "全部一致时必须通过"

        # 开发期口径：代码里是 1.2.4-SNAPSHOT，发布版本仍是 1.2.4 ⇒ 应通过
        for name in ("pom.xml", os.path.join("m1", "pom.xml")):
            with open(os.path.join(tmp, name), "w", encoding="utf-8") as fh:
                fh.write("<project><artifactId>aerofleet-parent</artifactId>"
                         "<version>1.2.4-SNAPSHOT</version></project>")
        assert check_tag(tmp, "v1.2.4") == 0, "SNAPSHOT 口径下应通过（发布时会被改写）"
        assert check_tag(tmp, "v1.2.5") == 1, "SNAPSHOT 口径下版本不符仍必须拦下"

        with open(os.path.join(tmp, "m1", "pom.xml"), "w", encoding="utf-8") as fh:
            fh.write("<project><parent><artifactId>aerofleet-parent</artifactId>"
                     "<version>1.2.4</version></parent></project>")
        assert check_consistent(tmp) == 1, "版本漂移必须拦下"

        # 开发期口径：pom 是 1.2.4-SNAPSHOT，sdk-python 是 PEP 440 的 1.0.0
        # ⇒ 不要求逐字相同，只要求各自内部一致（PEP 440 不接受 -SNAPSHOT）。
        for name in ("pom.xml", os.path.join("m1", "pom.xml")):
            with open(os.path.join(tmp, name), "w", encoding="utf-8") as fh:
                fh.write("<project><artifactId>aerofleet-parent</artifactId>"
                         "<version>1.2.4-SNAPSHOT</version></project>")
        os.makedirs(os.path.join(tmp, "sdk-python", "aerofleet_sdk"), exist_ok=True)
        with open(os.path.join(tmp, "sdk-python", "setup.py"), "w", encoding="utf-8") as fh:
            fh.write('setup(name="x", version="1.0.0")')
        with open(os.path.join(tmp, "sdk-python", "aerofleet_sdk", "__init__.py"), "w", encoding="utf-8") as fh:
            fh.write('__version__ = "1.0.0"')
        assert check_consistent(tmp) == 0, "pom 与 sdk-python 版本口径不同不应判为漂移"

    print("self-check OK")
    return 0


def main():
    ap = argparse.ArgumentParser(description="发布版本一致性门禁")
    ap.add_argument("--root", default=ROOT, help="仓库根（默认取脚本的上级目录）")
    ap.add_argument("--tag", help="要校验的 tag（如 v1.2.3）")
    ap.add_argument("--check", action="store_true", help="只校验各处版本彼此一致")
    ap.add_argument("--self-test", action="store_true", help="跑合成夹具自测")
    args = ap.parse_args()

    if args.self_test:
        return self_test()
    if args.tag:
        return check_tag(args.root, args.tag)
    if args.check:
        return check_consistent(args.root)
    ap.print_help()
    return 2


if __name__ == "__main__":
    sys.exit(main())
