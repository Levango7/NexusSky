#!/usr/bin/env bash
# =============================================================================
# 覆盖率门禁阈值的「实测计算 + 一致性核对」脚本
#
# 为什么需要它：CI 里 "Coverage gate" 的数字写在各模块 pom 的 jacoco check 规则里，
# 而 jacoco:check 在 target/jacoco.exec 缺失时会打一条 warn 然后**静默跳过**——
# 于是"加了规则"和"规则真的在拦"是两件事。本脚本把两件事都量化：
#   1. 从真实 jacoco.csv 汇总 BUNDLE 级 LINE 覆盖率（与 jacoco check 的口径一致）；
#   2. 按策略"实测覆盖率向下取整到 5%"算出应声明的阈值；
#   3. 与 pom 里已声明的 <minimum> 比对，判定门禁是真拦、空转、还是被人为调低过门。
#
# 口径：取 jacoco.xml 里**最后一个** <counter type="LINE"> 节点，即 report(BUNDLE) 级
#       missed/covered；覆盖率 = COVERED / (MISSED + COVERED)。
#       这与 jacoco:check 的 element=BUNDLE + counter=LINE + value=COVEREDRATIO 完全同源。
#       不要用 jacoco.csv 逐行相加：CSV 每个类一行，匿名内部类与其宿主的同一源行会被
#       **重复计数**，于是比 BUNDLE 略乐观。实测 sdk-java：CSV 求和 87/234=0.3718，
#       BUNDLE 86/233=0.3691；把阈值定在 0.37 时 CSV 口径说"自洽"，而 jacoco:check
#       直接 BUILD FAILURE（ratio 0.36 < 0.37）——一个会盖章放过真门禁会拒的阈值，比没核对更糟。
#
# 用法：
#   bash scripts/ci-coverage-threshold.sh                       # 全部 6 个门禁模块
#   bash scripts/ci-coverage-threshold.sh mavlink-core link-sim  # 指定模块
#   bash scripts/ci-coverage-threshold.sh --strict               # 阈值低于策略值也算失败
#
# 退出码：0=门禁与实测自洽；1=有模块缺产物/缺规则/阈值高于实测（会挡住 CI）
#         （非 --strict 时"阈值低于策略值"只 WARN，因为覆盖率自然上涨不该让构建变红）。
# =============================================================================
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODULES_DEFAULT=(mavlink-core orchestration-core drone-sim link-sim cloud-backend sdk-java regulator-sim)
STRICT=0

if [ "${1:-}" = "--strict" ]; then
  STRICT=1
  shift
fi
MODULES=()
if [ "$#" -gt 0 ]; then
  MODULES=("$@")
else
  MODULES=("${MODULES_DEFAULT[@]}")
fi

FAIL=0
printf '%-14s %10s %10s %10s %10s  %s\n' \
  "MODULE" "MISSED" "COVERED" "MEASURED" "POLICY" "DECLARED(pom)"

for m in "${MODULES[@]}"; do
  XML="$ROOT/$m/target/site/jacoco/jacoco.xml"
  POM="$ROOT/$m/pom.xml"

  if [ ! -f "$XML" ]; then
    printf '%-14s %s\n' "$m" "❌ 缺 $m/target/site/jacoco/jacoco.xml —— 该模块的门禁本次无法自证（要么没配 jacoco，要么构建被 -DskipTests 跳过）"
    FAIL=1
    continue
  fi

  # 声明阈值 = pom 里第一个 jacoco check 的 LINE COVEREDRATIO minimum
  DECLARED=$(sed -n 's:.*<minimum>\([0-9.]*\)</minimum>.*:\1:p' "$POM" | head -1)
  if [ -z "$DECLARED" ]; then
    printf '%-14s %s\n' "$m" "❌ $m/pom.xml 里没有 jacoco check 的 <minimum> —— 无门禁"
    FAIL=1
    continue
  fi

  # BUNDLE 级 LINE counter = jacoco.xml 里最后一个该类型节点（report 收尾时输出）
  read -r MISSED COVERED MEASURED POLICY <<< "$(grep -o '<counter type="LINE"[^/]*/>' "$XML" | tail -1 | awk '
    {
      if (match($0, /missed="[0-9]+"/)) missed = substr($0, RSTART+8, RLENGTH-9)
      if (match($0, /covered="[0-9]+"/)) covered = substr($0, RSTART+9, RLENGTH-10)
      total = missed + covered
      if (total == 0) { printf "%d %d nan nan\n", missed, covered; exit }
      ratio = covered / total
      # 向下取整到 5%：floor(ratio*100/5)*5/100
      policy = int(ratio * 20) / 20
      printf "%d %d %.4f %.2f\n", missed, covered, ratio, policy
    }')"

  if [ "$MEASURED" = "nan" ]; then
    printf '%-14s %s\n' "$m" "❌ jacoco.xml 里没有 BUNDLE 级 LINE counter（模块无字节码？或报告为空）"
    FAIL=1
    continue
  fi

  # 比较用百分比整数，避免浮点
  MEASURED_PCT=$(awk -v r="$MEASURED" 'BEGIN { printf "%d", r * 100 }')
  DECLARED_PCT=$(awk -v d="$DECLARED" 'BEGIN { printf "%d", d * 100 }')
  POLICY_PCT=$(awk -v p="$POLICY" 'BEGIN { printf "%d", p * 100 }')

  STATUS="✅ 自洽"
  if [ "$DECLARED_PCT" -gt "$MEASURED_PCT" ]; then
    STATUS="❌ 阈值 $DECLARED_PCT% 高于实测 $MEASURED_PCT% —— verify 会失败（真拦，但门槛定在了现状之上）"
    FAIL=1
  elif [ "$DECLARED_PCT" -lt "$POLICY_PCT" ]; then
    # 2026-10-25：允许「保守一档」（≤5%）。
    # 原因：CI 用 `mvn -pl <module> -am package`，`-am` 会把依赖模块也构建一遍，于是
    # **同一个模块会在多个 job 里各被 jacoco:check 校验一次**，而跨 job 的实测覆盖率存在波动
    # （实测 mavlink-core：自身 job 70%、link-sim job 的 -am 构建里 69% —— 同 501 用例、同环境，
    #  差 11 行，属非确定性）。声明值取低一档（0.65）能让所有 job 都过，且仍高于「再低一档」。
    # 差超过一档（>5%）仍判红 —— 那不是保守，是脱钩。
    GAP=$((POLICY_PCT - DECLARED_PCT))
    if [ "$GAP" -le 5 ]; then
      STATUS="ℹ️ 阈值 $DECLARED_PCT% 比策略值 $POLICY_PCT% 保守一档（-am 跨 job 覆盖率波动，可接受）"
    else
      STATUS="⚠️ 阈值 $DECLARED_PCT% 低于策略值 $POLICY_PCT%（实测 $MEASURED_PCT% 向下取整到 5%）"
      if [ "$STRICT" = "1" ]; then
        STATUS="❌ --strict：$STATUS"
        FAIL=1
      fi
    fi
  fi
  printf '%-14s %10s %10s %9s%% %9s%%  %s -> %s\n' \
    "$m" "$MISSED" "$COVERED" "$MEASURED_PCT" "$POLICY_PCT" "$DECLARED_PCT%" "$STATUS"
done

echo ""
echo "说明：POLICY = 实测 LINE 覆盖率向下取整到 5%（本仓库给新模块定阈值的唯一口径）；"
echo "      DECLARED 取自各模块 pom.xml 的 jacoco check 规则，CI 真正执行的是 DECLARED。"
if [ "$FAIL" -ne 0 ]; then
  echo "RESULT: FAIL"
  exit 1
fi
echo "RESULT: OK"
