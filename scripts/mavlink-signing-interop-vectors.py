#!/usr/bin/env python3
"""生成 MAVLink v2 签名**时间戳策略**的跨实现互操作向量（pymavlink 为参照实现）。

为什么需要它
------------
仓库里既有的 ``mavlink-signing-vectors.py`` 只证明一件事：**6 字节签名的值**与
pymavlink 逐字节相同。它没有证明**时间戳策略**相同——而后者正是 0-3 修复的核心：

* 发送侧：每发一帧 timestamp **+1**
  （pymavlink ``sign_packet`` 末行：``mav.signing.timestamp += 1``）；
* 接收侧：同一条流上 timestamp 必须**严格递增**，**相等即拒**
  （pymavlink ``check_signature``：``if timestamp <= stream_timestamps[stream_key]: return False``）。

本仓此前的接收端（``TimestampTracker.check``）写的是"相等放行"，与 pymavlink 不一致，
而且**等于允许把同一帧原样重放一次**——重放防护上的洞（类 Javadoc 写的是"相等即拒"，
与代码自相矛盾）。

本脚本做三件事
--------------
1. 用 pymavlink **打包并签名**一组场景帧（含"同一帧原样重发"这一真实重放形态）；
2. 用 pymavlink 自己的 ``check_signature`` 逐帧判定，把**判定结果**一并输出；
3. 输出 JSON：Java 侧（``MavlinkSigningInteropTest``）用同一组场景复算自己的签名校验
   与 timestamp 判定，逐条比对 pymavlink 的判定——**两边判定不一致即失败**。

帧的 payload 用 HEARTBEAT（msgId 0），与既有向量脚本一致。

用法
----
    python scripts/mavlink-signing-interop-vectors.py

输出 JSON 到 stdout（贴进 Java 测试常量）；自检结果走 stderr。
"""

import hashlib
import json
import struct
import sys

from pymavlink.dialects.v20 import common as mavlink2

# ---- 固定输入：绝不使用当前时间，否则向量不可复现 ----
SECRET = b"nexussky-interop-secret-key-32byte"   # 32 字节口令
LINK_ID = 0x07
SYSID = 42
COMPID = 1

# 接收端"当前签名时间戳"（10 微秒 tick，自 2015-01-01 起）。
# 取一个固定值，让 60 秒新流窗口可确定性复现。
# 注意：48 位空间上限是 281_474_976_710_655 tick（约公元 2907 年），
# 取值超出即回绕——本常量必须落在 [0, 2**48) 内（3.7e13 ≈ 2026 年的真实量级）。
NOW_TICKS = 37_000_000_000_000

# 其它流的 srcSystem（用于新流窗口场景）
SYSID_BEHIND = 43
SYSID_WITHIN = 44


def decode_ts48(six: bytes) -> int:
    """48 位小端时间戳解码，与 pymavlink 的 struct.Struct('<IH') 同一口径。"""
    low, high = struct.unpack("<IH", six)
    return low + (high << 32)


def make_sender(timestamp: int, src_system: int = SYSID, src_component: int = COMPID):
    """构造一个开启签发、且**下一帧时间戳恰为 timestamp** 的打包器。"""
    mav = mavlink2.MAVLink(None, srcSystem=src_system, srcComponent=src_component)
    mav.signing.secret_key = SECRET
    mav.signing.link_id = LINK_ID
    mav.signing.timestamp = timestamp
    mav.signing.sign_outgoing = True
    return mav


def make_receiver(now_ticks: int):
    """构造一个用于判定的接收端（secret_key 必须存在，check_signature 会 assert）。"""
    mav = mavlink2.MAVLink(None, srcSystem=0, srcComponent=0)
    mav.signing.secret_key = SECRET
    mav.signing.link_id = LINK_ID
    mav.signing.timestamp = now_ticks
    mav.signing.sign_outgoing = False
    return mav


def pack_heartbeat(timestamp: int, src_system: int = SYSID, src_component: int = COMPID) -> bytes:
    """打一帧 HEARTBEAT，签名块里的时间戳恰为 timestamp。"""
    mav = make_sender(timestamp, src_system, src_component)
    msg = mav.heartbeat_encode(custom_mode=684353, type=16, autopilot=9, base_mode=81,
                                system_status=4, mavlink_version=3)
    return bytes(bytearray(msg.pack(mav)))


def frame_meta(raw: bytes, name: str, verdict: bool, note: str) -> dict:
    sig_off = len(raw) - 13
    return {
        "name": name,
        "note": note,
        "signedFrameHex": raw.hex(),
        "frameLen": len(raw),
        "payloadLen": raw[1],
        "linkId": raw[sig_off],
        "timestampBytesHex": raw[sig_off + 1:sig_off + 7].hex(),
        "timestamp": decode_ts48(raw[sig_off + 1:sig_off + 7]),
        "signatureHex": raw[sig_off + 7:].hex(),
        # pymavlink 自己的判定结果（True=接受，False=拒绝）——Java 侧必须逐条一致
        "pymavlinkVerdict": bool(verdict),
        # 独立复算签名，确认布局解读一致
        "recomputedSigHex": hashlib.sha256(SECRET + raw[:sig_off + 7]).digest()[:6].hex(),
    }


def build_scenarios():
    """构造场景序列，并在**同一个接收端实例**上跑 pymavlink 的判定。"""
    receiver = make_receiver(NOW_TICKS)
    scenarios = []

    def judge(raw: bytes, name: str, note: str, src_system: int = SYSID,
              src_component: int = COMPID) -> None:
        accepted = receiver.check_signature(bytearray(raw), src_system, src_component)
        scenarios.append(frame_meta(raw, name, accepted, note))

    # ① 新流首帧：时间戳落在 60 秒窗口内 → 接受
    first = pack_heartbeat(NOW_TICKS - 1000)
    judge(first, "first-frame-new-stream",
          "新流首帧，时间戳落后 1000 tick（<60s 窗口）→ 官方判定接受")

    # ② 原样重发同一帧：时间戳**相等** → 官方判定拒绝（这正是仓库接收端此前放行的形态）
    judge(first, "exact-replay-same-timestamp",
          "把 ① 的帧原样重发：时间戳相等 → 官方判定拒绝（重放防护）")

    # ③ 更旧的时间戳 → 拒绝
    judge(pack_heartbeat(NOW_TICKS - 2000), "older-timestamp",
          "时间戳比基准更旧 → 官方判定拒绝")

    # ④ 更新的时间戳 → 接受
    judge(pack_heartbeat(NOW_TICKS - 999), "newer-timestamp",
          "时间戳比基准更新 → 官方判定接受")

    # ⑤ 新流但落后超过 60 秒 → 拒绝
    judge(pack_heartbeat(NOW_TICKS - 6_000_001, SYSID_BEHIND), "new-stream-too-far-behind",
          "新流但落后 6000001 tick（>60s）→ 官方判定拒绝",
          src_system=SYSID_BEHIND)

    # ⑥ 新流正好落后 60 秒（边界）→ 接受（官方用 `<` 比较，边界在内）
    judge(pack_heartbeat(NOW_TICKS - 6_000_000, SYSID_WITHIN), "new-stream-exactly-60s",
          "新流正好落后 6000000 tick（=60s 边界）→ 官方判定接受",
          src_system=SYSID_WITHIN)

    return scenarios


def observe_sender_increment():
    """观测官方发送侧：同一实例连发两帧，时间戳恰好 +1。"""
    mav = make_sender(NOW_TICKS - 500)
    t0 = mav.signing.timestamp
    msg = mav.heartbeat_encode(custom_mode=1, type=16, autopilot=9, base_mode=81,
                                system_status=4, mavlink_version=3)
    raw0 = bytes(bytearray(msg.pack(mav)))
    t1 = mav.signing.timestamp          # pymavlink 在 sign_packet 末尾 +1
    msg2 = mav.heartbeat_encode(custom_mode=2, type=16, autopilot=9, base_mode=81,
                                 system_status=4, mavlink_version=3)
    raw1 = bytes(bytearray(msg2.pack(mav)))
    t2 = mav.signing.timestamp
    return {
        "firstTimestamp": t0,
        "secondTimestamp": t1,
        "delta": t1 - t0,
        "thirdTimestamp": t2,
        "secondDelta": t2 - t1,
        "firstFrameHex": raw0.hex(),
        "secondFrameHex": raw1.hex(),
    }


def main() -> int:
    scenarios = build_scenarios()
    sender = observe_sender_increment()

    doc = {
        "reference": "pymavlink " + getattr(mavlink2, "__version__", "unknown"),
        "secretKeyHex": SECRET.hex(),
        "linkId": LINK_ID,
        "receiverTimestampTicks": NOW_TICKS,
        "replayWindowTicks": 6_000_000,
        "senderIncrement": sender,
        "scenarios": scenarios,
    }
    print(json.dumps(doc, indent=2))

    # ---- 自检：向量必须自洽，且覆盖我们关心的判定形态 ----
    problems = []
    for s in scenarios:
        if s["signatureHex"] != s["recomputedSigHex"]:
            problems.append(f"{s['name']}: 签名复算不一致")
    by_name = {s["name"]: s for s in scenarios}
    expected = {
        "first-frame-new-stream": True,
        "exact-replay-same-timestamp": False,
        "older-timestamp": False,
        "newer-timestamp": True,
        "new-stream-too-far-behind": False,
        "new-stream-exactly-60s": True,
    }
    for name, want in expected.items():
        got = by_name.get(name, {}).get("pymavlinkVerdict")
        if got != want:
            problems.append(f"{name}: pymavlink 判定={got}，与预期 {want} 不符")
    if sender["delta"] != 1 or sender["secondDelta"] != 1:
        problems.append(f"发送侧时间戳不是每帧 +1（delta={sender['delta']}）")

    if problems:
        print("SELF-CHECK FAILED:\n  - " + "\n  - ".join(problems), file=sys.stderr)
        return 1
    print(f"self-check OK: {len(scenarios)} scenarios, sender +1 confirmed", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
