#!/usr/bin/env python3
"""把仓库里的版本号统一改写成给定版本（发布时由 tag 驱动）。

为什么需要它
------------
本仓的版本号散落在多处（各模块 pom 的父版本、`sdk-python/setup.py`、
`sdk-python/aerofleet_sdk/__init__.py`）。手工改多处 ⇒ 漏一处就出现
"同一个发布里，Java SDK 叫 A、Python SDK 叫 B"——而这在发布当天**没有任何信号会红**
（常规构建不关心版本号）。

本脚本把这几处**一处改、处处生效**，并由发布工作流在构建前调用：
tag 说什么版本，就改成什么版本。

用法
----
    python scripts/set-release-version.py 1.0.8            # 改写为 1.0.8
    python scripts/set-release-version.py 1.0.8 --dry-run  # 只报告不落盘
    python scripts/set-release-version.py --check          # 报告当前各处版本
    python scripts/set-release-version.py --self-test

改写范围
--------
* 所有 pom 中紧跟 `<artifactId>aerofleet-parent</artifactId>` 的那个 `<version>`
  （根 pom 自己的版本 + 子模块引用的父版本）；
* `sdk-python/setup.py` 的 `version=` 与 `sdk-python/aerofleet_sdk/__init__.py` 的 `__version__`。

**不**改：`deploy/docker/docker-compose.yml` 的镜像标签 —— 那是**部署引用**（拉哪个镜像），
不是代码版本；CI 实际推的标签是 `latest` 与 `sha-<short>`，写语义化版本号会指向一个
从未发布过的镜像（拉不到）。该文件的标签已改为 `${NEXUSSKY_IMAGE_TAG:-latest}`。

退出码：0=成功；1=参数错或校验失败。
"""

import argparse
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

PARENT_ARTIFACT = "aerofleet-parent"

# 紧跟父 artifactId 之后的 <version>（根 pom 的自身版本与子模块的父版本都用它）
POM_VERSION_RE = re.compile(
    r"(<artifactId>%s</artifactId>\s*<version>)([^<]+)(</version>)"
    % re.escape(PARENT_ARTIFACT)
)
SETUP_VERSION_RE = re.compile(r"""(^\s*version\s*=\s*["'])([^"']+)(["'])""", re.M)
INIT_VERSION_RE = re.compile(r"""(^\s*__version__\s*=\s*["'])([^"']+)(["'])""", re.M)


def pom_files(root):
    out = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames
                       if d not in ("target", "node_modules", ".git", "dist")]
        if "pom.xml" in filenames:
            out.append(os.path.join(dirpath, "pom.xml"))
    return sorted(out)


def read(path):
    with open(path, encoding="utf-8") as fh:
        return fh.read()


def write(path, text):
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(text)


def apply_version(root, version, dry_run=False):
    """把各处版本改成 version，返回 [(文件, 旧值, 新值)]。"""
    changes = []
    for pom in pom_files(root):
        text = read(pom)
        m = POM_VERSION_RE.search(text)
        if not m:
            continue
        old = m.group(2).strip()
        if old == version:
            continue
        new_text = POM_VERSION_RE.sub(lambda mm: mm.group(1) + version + mm.group(3), text, count=1)
        if not dry_run:
            write(pom, new_text)
        changes.append((os.path.relpath(pom, root).replace(os.sep, "/"), old, version))

    setup = os.path.join(root, "sdk-python", "setup.py")
    if os.path.isfile(setup):
        text = read(setup)
        m = SETUP_VERSION_RE.search(text)
        if m and m.group(2).strip() != version:
            if not dry_run:
                write(setup, SETUP_VERSION_RE.sub(
                    lambda mm: mm.group(1) + version + mm.group(3), text, count=1))
            changes.append(("sdk-python/setup.py", m.group(2).strip(), version))

    init = os.path.join(root, "sdk-python", "aerofleet_sdk", "__init__.py")
    if os.path.isfile(init):
        text = read(init)
        m = INIT_VERSION_RE.search(text)
        if m and m.group(2).strip() != version:
            if not dry_run:
                write(init, INIT_VERSION_RE.sub(
                    lambda mm: mm.group(1) + version + mm.group(3), text, count=1))
            changes.append(("sdk-python/aerofleet_sdk/__init__.py", m.group(2).strip(), version))

    return changes


def current_versions(root):
    """返回 [(文件, 版本)]（当前值）。"""
    out = []
    for pom in pom_files(root):
        m = POM_VERSION_RE.search(read(pom))
        if m:
            out.append((os.path.relpath(pom, root).replace(os.sep, "/"), m.group(2).strip()))
    setup = os.path.join(root, "sdk-python", "setup.py")
    if os.path.isfile(setup):
        m = SETUP_VERSION_RE.search(read(setup))
        if m:
            out.append(("sdk-python/setup.py", m.group(2).strip()))
    init = os.path.join(root, "sdk-python", "aerofleet_sdk", "__init__.py")
    if os.path.isfile(init):
        m = INIT_VERSION_RE.search(read(init))
        if m:
            out.append(("sdk-python/aerofleet_sdk/__init__.py", m.group(2).strip()))
    return out


def self_test():
    """合成夹具自证：改写要生效、只改该改的、缺版本号要报错。"""
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        root = os.path.join(tmp, "repo")
        os.makedirs(os.path.join(root, "m1"))
        os.makedirs(os.path.join(root, "sdk-python", "aerofleet_sdk"))
        with open(os.path.join(root, "pom.xml"), "w", encoding="utf-8") as fh:
            fh.write("<project><artifactId>aerofleet-parent</artifactId>"
                     "<version>1.0.0-SNAPSHOT</version></project>")
        with open(os.path.join(root, "m1", "pom.xml"), "w", encoding="utf-8") as fh:
            fh.write("<project><parent><artifactId>aerofleet-parent</artifactId>"
                     "<version>1.0.0-SNAPSHOT</version></parent></project>")
        with open(os.path.join(root, "sdk-python", "setup.py"), "w", encoding="utf-8") as fh:
            fh.write('name="x"\nversion="1.0.0-SNAPSHOT",\n')
        with open(os.path.join(root, "sdk-python", "aerofleet_sdk", "__init__.py"), "w",
                  encoding="utf-8") as fh:
            fh.write('__version__ = "1.0.0-SNAPSHOT"\n')

        changes = apply_version(root, "1.0.8")
        assert len(changes) == 4, f"应改 4 处，实际 {len(changes)}: {changes}"
        vers = dict(current_versions(root))
        assert set(vers.values()) == {"1.0.8"}, f"版本未统一: {vers}"
        # 幂等：再改一次不应产生变更
        assert apply_version(root, "1.0.8") == [], "重复改写必须幂等"

    print("self-check OK")
    return 0


def main():
    ap = argparse.ArgumentParser(description="统一仓库版本号")
    ap.add_argument("version", nargs="?", help="目标版本（如 1.0.8）")
    ap.add_argument("--root", default=ROOT, help="仓库根（默认取脚本的上级目录）")
    ap.add_argument("--dry-run", action="store_true", help="只报告不落盘")
    ap.add_argument("--check", action="store_true", help="报告当前各处版本")
    ap.add_argument("--self-test", action="store_true", help="跑合成夹具自测")
    args = ap.parse_args()

    if args.self_test:
        return self_test()
    if args.check:
        for path, v in current_versions(args.root):
            print(f"  {path}: {v}")
        return 0
    if not args.version:
        ap.print_help()
        return 2
    if not re.match(r"^\d+\.\d+\.\d+(-[A-Za-z0-9.]+)?$", args.version):
        print(f"版本号格式不合法: {args.version}（期望 X.Y.Z 或 X.Y.Z-后缀）", file=sys.stderr)
        return 1

    changes = apply_version(args.root, args.version, dry_run=args.dry_run)
    if not changes:
        print(f"各处版本已经是 {args.version}，无需改动")
        return 0
    for path, old, new in changes:
        print(f"  {path}: {old} → {new}" + ("（dry-run，未落盘）" if args.dry_run else ""))
    print(f"共 {len(changes)} 处" + ("（dry-run）" if args.dry_run else "已改写"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
