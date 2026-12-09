#!/usr/bin/env bash
# 定位本仓构建出来的产物 jar（**版本无关**），输出 KEY=VALUE 行。
#
# 为什么需要它
# ------------
# 版本号过去被写死在一堆脚本与编排文件里：
#     java -jar cloud-backend/target/aerofleet-cloud-backend-0.1.0-SNAPSHOT.jar
#     command: java -jar aerofleet-drone-sim-0.1.0-SNAPSHOT-shaded.jar
# 而版本号**是会变的**（每次发版）。每写死一处，就是一次已经排期的故障：
# 改版本号 → CI/脚本/compose 找不到产物 → 步骤直接红。
# 单一真相源只保留 poms / setup.py / __init__.py 一处，其余地方一律**按前缀找产物**。
#
# 用法
# ----
#   bash scripts/ci-jars.sh                      # 打印已找到的产物（找不到的跳过）
#   bash scripts/ci-jars.sh --require backend    # 指定必须存在的产物，缺则退出码 1
#
# 输出（示例）
#   BACKEND_JAR=/.../aerofleet-cloud-backend-1.0.8-SNAPSHOT.jar
#   DRONE_SIM_JAR=/.../aerofleet-drone-sim-1.0.8-SNAPSHOT-shaded.jar
#
# CI 里最省事的接法（变量直接进后续步骤）
#   - name: Locate built jars
#     run: bash scripts/ci-jars.sh --require backend,drone-sim >> "$GITHUB_ENV"
#     ...
#     java -jar "$BACKEND_JAR" --spring.profiles.active=dev

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

require_keys=""
if [ "${1:-}" = "--require" ]; then
    require_keys="${2:-}"
    shift 2 || true
fi

# 找产物：按**前缀**匹配，不认版本号。
# 排除 sources / javadoc / tests jar（它们与主 jar 同前缀，通配会一起命中）。
# shaded 产物优先（runnable jar 才是真正要跑的那个），没有 shaded 再退回普通 jar。
find_jar() { # <target 目录> <产物文件名前缀>
    local dir="$1" prefix="$2"
    local found=""
    found="$(find "$ROOT/$dir" -maxdepth 1 -type f -name "${prefix}*-shaded.jar" \
        2>/dev/null | sort | head -1 || true)"
    if [ -z "$found" ]; then
        found="$(find "$ROOT/$dir" -maxdepth 1 -type f -name "${prefix}*.jar" \
            ! -name '*-sources.jar' ! -name '*-javadoc.jar' ! -name '*-tests.jar' \
            2>/dev/null | sort | head -1 || true)"
    fi
    printf '%s\n' "$found"
}

declare -a FOUND=()
missing=0

# 短名 ↔ 输出变量名
env_name() {
    case "$1" in
        backend) printf 'BACKEND_JAR\n' ;;
        drone-sim) printf 'DRONE_SIM_JAR\n' ;;
        link-sim) printf 'LINK_SIM_JAR\n' ;;
        *) printf '%s\n' "$1" ;;
    esac
}

collect() { # <短名> <target 目录> <前缀>
    local key="$1" dir="$2" prefix="$3"
    local found required=0
    case ",${require_keys}," in
        *",${key},"*) required=1 ;;
    esac
    found="$(find_jar "$dir" "$prefix")"
    if [ -z "$found" ]; then
        if [ "$required" -ne 0 ]; then
            echo "找不到必需的产物 jar：$ROOT/$dir 下以 ${prefix} 开头的 .jar（先构建？）" >&2
            missing=1
        fi
        return 0
    fi
    FOUND+=("$(env_name "$key")=${found}")
}

collect backend cloud-backend/target aerofleet-cloud-backend-
collect drone-sim drone-sim/target aerofleet-drone-sim-
collect link-sim link-sim/target aerofleet-link-sim-

if [ "$missing" -ne 0 ]; then
    echo "缺少必需的产物 jar（--require ${require_keys}）" >&2
    exit 1
fi

printf '%s\n' "${FOUND[@]}"
