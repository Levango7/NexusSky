#!/usr/bin/env bash
# AeroFleet Failsafe regression (Linux/CI): link-loss mid-mission must trigger
# the vehicle-side failsafe RTL (PX4 NAV_DLLC_ACT behavior), the cloud must
# flag offline during the blackout, and the drone must land by itself.
# Preconditions: cloud-backend (8080/14550) already running.
set -u
Base="http://localhost:8080/api/v1"
Fail=0
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

step()  { echo "== $1"; }
check() {
    if [ "$2" = "true" ]; then echo "   PASS: $1"; else echo "   FAIL: $1"; Fail=1; fi
}

# 0. backend online
curl -sf "$Base/drones" >/dev/null || { echo "backend not running, abort"; exit 1; }

# 1. fault drone on 14541 (backend default discovery includes it)
step "start fault drone (sysid=9, link-loss@60s:45s)"
SIM_JAR="$(bash "$ROOT/scripts/ci-jars.sh" | sed -n 's/^DRONE_SIM_JAR=//p' || true)"
if [ -z "$SIM_JAR" ]; then
    echo "找不到 drone-sim 产物 jar（drone-sim/target 下没有 aerofleet-drone-sim-*.jar），先构建" >&2
    exit 1
fi
java -jar "$SIM_JAR" \
    --port 14541 --sysid 9 --name AF-FAILSAFE-01 --scenario link-loss:60:45 &
SIM_PID=$!

registered=false
for i in $(seq 1 20); do
    sleep 1
    if curl -sf "$Base/drones" | grep -q '"sysid":9'; then registered=true; break; fi
done
check "fault drone online (sysid=9)" "$registered"
if [ "$registered" != "true" ]; then kill $SIM_PID 2>/dev/null; exit 1; fi

# 2. long mission, blackout lands mid-flight
step "upload long mission and launch"
up=$(curl -sf -X POST "$Base/drones/9/mission" -H 'Content-Type: application/json' -d '{
  "items":[
    {"cmd":"takeoff","lat":22.5907,"lon":113.9345,"alt":30,"holdTime":0},
    {"cmd":"waypoint","lat":22.5924,"lon":113.9345,"alt":50,"holdTime":1},
    {"cmd":"waypoint","lat":22.5924,"lon":113.9370,"alt":50,"holdTime":1},
    {"cmd":"waypoint","lat":22.5907,"lon":113.9370,"alt":50,"holdTime":1},
    {"cmd":"rtl","lat":22.5907,"lon":113.9345,"alt":0,"holdTime":0}
  ]}')
echo "$up" | grep -q '"status":"ok"' && check "mission upload" true || check "mission upload" false

curl -sf -X POST "$Base/drones/9/commands" -H 'Content-Type: application/json' -d '{"type":"arm"}' >/dev/null && check "arm" true || check "arm" false
curl -sf -X POST "$Base/drones/9/commands" -H 'Content-Type: application/json' -d '{"type":"start_mission"}' >/dev/null && check "start mission" true || check "start mission" false

# 3. silent observation: offline during blackout, RTL after recovery, landed
# 有界轮询（≤225s）：CI 实测 130s 固定窗口截止时仍在 RTL 末段下降
# （[130s] online=True mode=RTL；本地约 100s 已完成落地），需放宽上限；
# 三项链式证据齐备即提前退出，真回归仍由 225s 封顶兜底。
step "silent observation of the failsafe chain (up to 225s, exits early once landed)"
sawOffline=false; sawRtl=false; sawLanded=false
for i in $(seq 1 45); do
    sleep 5
    row=$(curl -sf "$Base/drones" 2>/dev/null || true)
    [ -z "$row" ] && continue
    d9=$(echo "$row" | python3 -c '
import sys, json
for d in json.load(sys.stdin):
    if d["sysid"] == 9:
        print(d["online"], d["mode"], d.get("armed", False))
        break
' 2>/dev/null || true)
    [ -z "$d9" ] && continue
    online=$(echo "$d9" | cut -d" " -f1)
    mode=$(echo "$d9" | cut -d" " -f2)
    armed=$(echo "$d9" | cut -d" " -f3)
    echo "   [$((i*5))s] online=$online mode=$mode"
    [ "$online" = "False" ] && sawOffline=true
    [ "$online" = "True" ] && [ "$mode" = "RTL" ] && sawRtl=true
    # 地面态标签：sim 与真 PX4 同口径（AUTO/LOITER→HOLD）；历史 STANDBY 已随 P2-F3 打包字对齐废弃
    [ "$online" = "True" ] && [ "$mode" = "HOLD" ] && [ "$armed" = "False" ] && [ $i -gt 14 ] && sawLanded=true
    # 证据齐备即提前退出；真回归由 225s 封顶兜底（三项仍缺则判负）
    if [ "$sawOffline" = "true" ] && [ "$sawRtl" = "true" ] && [ "$sawLanded" = "true" ]; then break; fi
done

check "cloud flagged offline during blackout" "$sawOffline"
check "vehicle self-RTL after failsafe (seen online as RTL)" "$sawRtl"
check "vehicle landed by itself (HOLD, disarmed)" "$sawLanded"

kill $SIM_PID 2>/dev/null
if [ $Fail -eq 0 ]; then echo "ALL FAILSAFE TESTS PASSED"; exit 0
else echo "FAILSAFE TESTS FAILED"; exit 1; fi
