#!/usr/bin/env python3
"""发布配置齐备性门禁。

为什么需要它
------------
本批修的缺陷本质是"**发布链路整段缺失**"：
`scripts/publish-maven.sh` 调 `mvn deploy -P release`，而 `release` profile、
`maven-gpg-plugin`、`distributionManagement` **全都不存在** ⇒ 那条命令必然失败；
`docs/RELEASE.md` 还在让人"取消 pom 里被注释的插件的注释"——那些注释根本不存在。

而这类缺陷**不会被任何现有门禁发现**：常规构建不需要发布配置（gpg 插件只在
profile 内、默认构建不解析它），所以"发布配置缺失"在 CI 上是全绿的，直到某天
真要发布才发现。本脚本把"发布配置齐备"变成会红的断言。

检查项：
1. `sdk-java/pom.xml` 的 `release` profile 里**同时**有 `maven-gpg-plugin` 与
   `distributionManagement`（缺一个 ⇒ `mvn -P release deploy` 都不成）；
2. `release` profile 里的 gpg 插件版本走根 pom 的版本台账（不写字面量）；
3. `.github/workflows/release.yml` 存在，且引用了版本校验脚本
   （tag 与版本不一致时必须在**构建之前**失败）；
4. `release.yml` 复用已钉版本的 trivy-action 出 SBOM（不引浮动 ref）。

用法：
    python scripts/check-release-config.py [--root .] [--self-test]
退出码：0=齐备；1=有缺口。
"""

import argparse
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

SDK_POM = os.path.join("sdk-java", "pom.xml")
ROOT_POM = "pom.xml"
WORKFLOW = os.path.join(".github", "workflows", "release.yml")
VERSION_SCRIPT = "scripts/check-release-version.py"


def _release_profile_block(pom_text):
    """取 <profile>…</profile> 中 id 为 release 的那一段。"""
    for m in re.finditer(r"<profile>(.*?)</profile>", pom_text, re.S):
        if re.search(r"<id>\s*release\s*</id>", m.group(1)):
            return m.group(1)
    return None


def check(root):
    problems = []

    sdk_pom_path = os.path.join(root, SDK_POM)
    if not os.path.isfile(sdk_pom_path):
        problems.append(f"缺 {SDK_POM}")
    else:
        text = open(sdk_pom_path, encoding="utf-8").read()
        block = _release_profile_block(text)
        if block is None:
            problems.append(
                f"{SDK_POM} 里没有 release profile —— `mvn deploy -P release` 会直接失败"
                "（profile not found）")
        else:
            if "maven-gpg-plugin" not in block:
                problems.append(f"{SDK_POM} 的 release profile 里没有 maven-gpg-plugin"
                                " ⇒ 产物不会被签名")
            if "<distributionManagement>" not in block:
                problems.append(f"{SDK_POM} 的 release profile 里没有 distributionManagement"
                                " ⇒ `mvn deploy` 无处可发")
            if re.search(r"<artifactId>maven-gpg-plugin</artifactId>\s*<version>[0-9]", block):
                problems.append(f"{SDK_POM} 的 gpg 插件版本写死了字面量 —— "
                                "按本仓规矩应走根 pom 的版本台账")

    root_pom_path = os.path.join(root, ROOT_POM)
    if not os.path.isfile(root_pom_path):
        problems.append(f"缺 {ROOT_POM}")
    else:
        rtext = open(root_pom_path, encoding="utf-8").read()
        if "gpg-plugin.version" not in rtext:
            problems.append(f"{ROOT_POM} 的版本台账里没有 gpg-plugin.version"
                            " ⇒ gpg 插件版本无处统一管理")

    wf_path = os.path.join(root, WORKFLOW)
    if not os.path.isfile(wf_path):
        problems.append(f"缺 {WORKFLOW} —— 没有 tag 触发的发布通路")
    else:
        wtext = open(wf_path, encoding="utf-8").read()
        if VERSION_SCRIPT not in wtext:
            problems.append(f"{WORKFLOW} 没有引用 {VERSION_SCRIPT}"
                            " ⇒ tag 与版本不一致时不会在构建前失败")
        if "trivy-action@v" not in wtext:
            problems.append(f"{WORKFLOW} 里没有钉版本的 trivy-action"
                            " ⇒ SBOM 步骤要么缺失、要么用了浮动 ref")
        elif re.search(r"trivy-action@(master|main|v\d+)(?![\d.])", wtext):
            problems.append(f"{WORKFLOW} 的 trivy-action 用了浮动 ref —— "
                            "上游当天合进什么，本仓当天就换成了什么")
        # tag 是 v1.2.3，而 set-release-version.py 只接受 1.2.3（见该脚本的格式校验）。
        # 把 github.ref_name 原样塞进 TAG_VERSION 会让发布第一步必败——2026-12-20 复核
        # 实测到这一条，故在配置门禁里钉住「先去 v 再调用」。
        if re.search(r"TAG_VERSION:\s*\$\{\{\s*github\.ref_name\s*\}\}", wtext):
            problems.append(f"{WORKFLOW} 把带 v 前缀的 github.ref_name 直接当 TAG_VERSION"
                            " ⇒ set-release-version.py 会以版本号格式不合法退出")
        if not re.search(r'TAG_VERSION="?\$\{TAG#v\}"?', wtext):
            problems.append(f"{WORKFLOW} 没有在调用 set-release-version.py 前执行 "
                            "TAG_VERSION=\"${TAG#v}\"（去掉 tag 的 v 前缀）")
        # 2026-12-20 复核：tag 推送会同时拉起 CI 与 release；只有等待同一 SHA 的 CI
        # 至少一条 success 才能发布，否则 CI 仍可能红着而 SDK 已不可撤回地发布出去。
        if "needs: verify-ci" not in wtext or "actions/workflows/ci.yml/runs" not in wtext:
            problems.append(f"{WORKFLOW} 没有等待同 SHA 的 CI 成功后发布"
                            "（缺 verify-ci job / needs: verify-ci / ci.yml runs API 轮询）")

    if problems:
        print("发布配置不齐备：", file=sys.stderr)
        for p in problems:
            print("  - " + p, file=sys.stderr)
        return 1
    print("发布配置齐备（release profile + gpg + distributionManagement + release.yml 接线）")
    return 0


def self_test():
    """合成夹具自证：缺 profile / 缺插件 / 缺 workflow 都要能拦。"""
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        root = os.path.join(tmp, "repo")
        os.makedirs(os.path.join(root, "sdk-java"))
        os.makedirs(os.path.join(root, ".github", "workflows"))
        os.makedirs(os.path.join(root, "scripts"))

        with open(os.path.join(root, ROOT_POM), "w", encoding="utf-8") as fh:
            fh.write("<project><properties><gpg-plugin.version>3.2.4</gpg-plugin.version>"
                     "</properties></project>")
        good_profile = (
            "<profiles><profile><id>release</id>"
            "<build><plugins><plugin><artifactId>maven-gpg-plugin</artifactId>"
            "<version>${gpg-plugin.version}</version></plugin></plugins></build>"
            "<distributionManagement><repository><id>ossrh</id></repository>"
            "</distributionManagement></profile></profiles>")
        with open(os.path.join(root, SDK_POM), "w", encoding="utf-8") as fh:
            fh.write("<project>" + good_profile + "</project>")
        with open(os.path.join(root, WORKFLOW), "w", encoding="utf-8") as fh:
            fh.write("jobs:\n"
                     "  verify-ci:\n    steps:\n"
                     "      - run: gh api repos/x/actions/workflows/ci.yml/runs\n"
                     "  r:\n    needs: verify-ci\n    steps:\n"
                     "      - run: |\n"
                     "          TAG_VERSION=\"${TAG#v}\"\n"
                     "      - run: python3 scripts/check-release-version.py --tag v1\n"
                     "      - uses: aquasecurity/trivy-action@v0.36.0\n")
        with open(os.path.join(root, VERSION_SCRIPT), "w", encoding="utf-8") as fh:
            fh.write("# stub\n")

        assert check(root) == 0, "齐备时必须通过"

        # 缺 release profile
        with open(os.path.join(root, SDK_POM), "w", encoding="utf-8") as fh:
            fh.write("<project/>")
        assert check(root) == 1, "缺 release profile 必须拦下"

        # 缺 distributionManagement
        with open(os.path.join(root, SDK_POM), "w", encoding="utf-8") as fh:
            fh.write("<project><profiles><profile><id>release</id>"
                     "<build><plugins><plugin><artifactId>maven-gpg-plugin</artifactId>"
                     "<version>${gpg-plugin.version}</version></plugin></plugins></build>"
                     "</profile></profiles></project>")
        assert check(root) == 1, "缺 distributionManagement 必须拦下"

        # 缺 workflow
        with open(os.path.join(root, SDK_POM), "w", encoding="utf-8") as fh:
            fh.write("<project>" + good_profile + "</project>")
        os.remove(os.path.join(root, WORKFLOW))
        assert check(root) == 1, "缺 release.yml 必须拦下"

        # 浮动 ref
        with open(os.path.join(root, WORKFLOW), "w", encoding="utf-8") as fh:
            fh.write("jobs:\n  r:\n    steps:\n"
                     "      - run: python3 scripts/check-release-version.py --tag v1\n"
                     "      - uses: aquasecurity/trivy-action@master\n")
        assert check(root) == 1, "浮动 ref 必须拦下"

        # 带 v 的 tag 原样传给 set-release-version：发布第一步必败，必须拦下
        with open(os.path.join(root, WORKFLOW), "w", encoding="utf-8") as fh:
            fh.write("jobs:\n  r:\n    env:\n"
                     "      TAG_VERSION: ${{ github.ref_name }}\n"
                     "    steps:\n"
                     "      - run: TAG_VERSION=\"${TAG#v}\"\n"
                     "      - run: python3 scripts/check-release-version.py --tag v1\n"
                     "      - uses: aquasecurity/trivy-action@v0.36.0\n")
        assert check(root) == 1, "把带 v 的 tag 原样当版本必须拦下"

    print("self-check OK")
    return 0


def main():
    ap = argparse.ArgumentParser(description="发布配置齐备性门禁")
    ap.add_argument("--root", default=ROOT, help="仓库根（默认取脚本的上级目录）")
    ap.add_argument("--self-test", action="store_true", help="跑合成夹具自测")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    return check(args.root)


if __name__ == "__main__":
    sys.exit(main())
