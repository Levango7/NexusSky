#!/usr/bin/env python3
"""Docker 构建上下文体积门禁：超过上限就失败。

为什么需要它
------------
本仓的构建上下文是**仓库根**（`ci.yml` 的 `docker build ... .`，以及
`deploy/docker/docker-compose.yml` 的 `context: ../..`）。而 Docker **只读构建上下文
根目录的 `.dockerignore`** —— 此前那份清单放在 `deploy/docker/` 下，等于从未生效：

* `gcs-web/node_modules` ≈ 170MB
* 各模块 `target/` ≈ 190MB
* `.git` ≈ 62MB
* `.coord/`（本机 agent 协作态）≈ 17MB

⇒ 单次上下文 ≥ 250MB，CI 的 `docker-build` job 三个镜像**各传一次**。
本脚本按 `.dockerignore` 的语义算出**实际会进上下文**的体积，超限即失败；
顺带打印体积占比前几名，让失败可直接定位（不用猜是哪个目录）。

用法
----
    python scripts/check-docker-context-size.py [--limit-mb 30] [--root .]
    python scripts/check-docker-context-size.py --self-test

退出码：0=在上限内；1=超限或读不到 .dockerignore。
"""

import argparse
import fnmatch
import os
import sys

DEFAULT_LIMIT_MB = 30

# .dockerignore 语义（简化到本仓实际用到的形态，够用且不引第三方依赖）：
#   · 空行与 # 开头为注释
#   · **/x  匹配任意层级目录下的 x
#   · x/    匹配任意层级目录下的 x（Docker 的前缀匹配）
#   · x     匹配根下的 x（及其内容）
#   · 后写的规则覆盖先写的（"最后命中者胜"）
#   · ! 前缀表示"取消排除"（本仓未用，但实现之，避免语义错)


def parse_patterns(text):
    """把 .dockerignore 文本解析成 [(pattern, negated)] 列表。"""
    out = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        negated = line.startswith("!")
        if negated:
            line = line[1:]
        out.append((line.rstrip("/"), negated))
    return out


def _match(pattern, rel_path):
    """pattern 是否命中 rel_path（相对仓库根、正斜杠分隔）。"""
    if pattern.startswith("**/"):
        tail = pattern[3:]
        return fnmatch.fnmatch(rel_path, tail) or ("/" + rel_path).endswith("/" + tail)
    if "/" in pattern:
        # 目录模式：命中该目录本身或其子路径
        return rel_path == pattern or rel_path.startswith(pattern + "/")
    # 顶层名模式：命中任意层级下的同名项
    parts = rel_path.split("/")
    return any(fnmatch.fnmatch(p, pattern) for p in parts)


def is_excluded(rel_path, patterns):
    """最后命中的规则决定结果；未命中则不排除。"""
    excluded = False
    for pattern, negated in patterns:
        if _match(pattern, rel_path):
            excluded = not negated
    return excluded


def collect(root, patterns):
    """遍历仓库，返回 [(相对路径, 字节数)]（已排除的跳过）。"""
    files = []
    for dirpath, dirnames, filenames in os.walk(root):
        rel_dir = os.path.relpath(dirpath, root).replace(os.sep, "/")
        if rel_dir == ".":
            rel_dir = ""
        # 目录级排除：整个子树都不进上下文
        keep_dirs = []
        for d in dirnames:
            rel = (rel_dir + "/" + d) if rel_dir else d
            if not is_excluded(rel, patterns):
                keep_dirs.append(d)
        dirnames[:] = keep_dirs
        for f in filenames:
            rel = (rel_dir + "/" + f) if rel_dir else f
            if is_excluded(rel, patterns):
                continue
            full = os.path.join(dirpath, f)
            try:
                size = os.path.getsize(full)
            except OSError:
                continue
            files.append((rel, size))
    return files


def measure(root):
    """返回 (总字节, [(相对路径, 字节)])。"""
    ignore_path = os.path.join(root, ".dockerignore")
    if not os.path.isfile(ignore_path):
        raise FileNotFoundError(
            "仓库根没有 .dockerignore —— Docker 只读上下文根目录的那份，"
            "放在 deploy/docker/ 下等于从未生效")
    with open(ignore_path, encoding="utf-8") as fh:
        patterns = parse_patterns(fh.read())
    files = collect(root, patterns)
    return sum(s for _, s in files), files


def human(n):
    return f"{n / (1024 * 1024):.1f} MB"


def check(root, limit_mb):
    total, files = measure(root)
    limit = limit_mb * 1024 * 1024
    top = sorted(files, key=lambda x: -x[1])[:8]
    print(f"构建上下文（按 .dockerignore 过滤后）：{human(total)}，共 {len(files)} 个文件")
    for rel, size in top:
        print(f"    {human(size):>10}  {rel}")
    if total > limit:
        print(f"超限：{human(total)} > 上限 {limit_mb}MB", file=sys.stderr)
        print("排查顺序：① .dockerignore 是否在**仓库根**（Docker 只读上下文根的那份）；"
              "② 是否漏了 node_modules / target / .git / .coord 的规则。", file=sys.stderr)
        return 1
    print(f"在上限内（{human(total)} ≤ {limit_mb}MB）")
    return 0


def self_test():
    """合成夹具自证：超限能拦、没超限不误拦、缺 .dockerignore 要报错。"""
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        root = os.path.join(tmp, "repo")
        os.makedirs(os.path.join(root, "gcs-web", "node_modules"))
        with open(os.path.join(root, ".dockerignore"), "w", encoding="utf-8") as fh:
            fh.write("**/node_modules\n**/target\n")
        with open(os.path.join(root, "gcs-web", "node_modules", "big.js"), "w", encoding="utf-8") as fh:
            fh.write("x" * 4096)
        with open(os.path.join(root, "app.jar"), "w", encoding="utf-8") as fh:
            fh.write("y" * 1024)

        total, files = measure(root)
        assert not any("node_modules" in rel for rel, _ in files), "node_modules 没被排除"
        # .dockerignore 自身也会进上下文（Docker 会把它发给 daemon），故按文件数算更稳
        assert 0 < total < 4096, f"被排除的 node_modules 不该计入，实际 {total}"

        # 超限能拦
        big = os.path.join(root, "big.bin")
        with open(big, "wb") as fh:
            fh.write(b"z" * (2 * 1024 * 1024))
        assert check(root, 1) == 1, "超限必须失败"
        assert check(root, 64) == 0, "未超限不应误拦"

        # 缺 .dockerignore 必须报错（而不是"没有清单就都算进去"）
        os.remove(os.path.join(root, ".dockerignore"))
        try:
            measure(root)
        except FileNotFoundError:
            pass
        else:
            raise AssertionError("缺 .dockerignore 时应当抛错")

    print("self-check OK")
    return 0


def main():
    ap = argparse.ArgumentParser(description="Docker 构建上下文体积门禁")
    ap.add_argument("--limit-mb", type=int, default=DEFAULT_LIMIT_MB,
                    help=f"上限（MB），默认 {DEFAULT_LIMIT_MB}")
    ap.add_argument("--root", default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                    help="仓库根（默认取脚本的上级目录）")
    ap.add_argument("--self-test", action="store_true", help="跑合成夹具自测")
    args = ap.parse_args()

    if args.self_test:
        return self_test()
    try:
        return check(args.root, args.limit_mb)
    except FileNotFoundError as e:
        print(f"FAIL: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
