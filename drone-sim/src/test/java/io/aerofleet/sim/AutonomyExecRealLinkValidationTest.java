package io.aerofleet.sim;

import io.aerofleet.linksim.LinkSimMain;
import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.CommandAck;
import io.aerofleet.mavlink.messages.CommandLong;
import io.aerofleet.mavlink.messages.Heartbeat;
import io.aerofleet.mavlink.messages.MissionAckMsg;
import io.aerofleet.mavlink.messages.MissionCountMsg;
import io.aerofleet.mavlink.messages.MissionCurrent;
import io.aerofleet.mavlink.messages.MissionItemInt;
import io.aerofleet.mavlink.messages.MissionRequestInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 执行级在<b>真实 UDP 链路</b>下的响应时延与 failsafe 仲裁验证
 * （GAPS §三 item (b)：此前仅虚拟时钟模拟，本刀用 link-sim 损伤链路实测）。
 *
 * <p>拓扑：GCS socket → link-sim 桥（{@code lte} 画像：45ms 单向延迟 ±35ms
 * 抖动 + GE 丢包）→ 真实 {@link VirtualDrone}（{@code --autonomy-exec}）。
 * 无人机配 {@code --gcs-host 127.0.0.1:<桥端口>}，使<b>下行遥测也过桥</b>，
 * 上下行都经真实 UDP 套接字 + 真实损伤引擎转发（非进程内替身）。
 *
 * <p>本类<b>只积累证据，不翻默认</b>：{@code --autonomy-exec} 仍由显式
 * CLI 开启（{@link SimConfig#autonomyExecEnabled} 默认 false 不变）。
 *
 * <p>两条可观测证据（均经损伤链路到达 GCS）：
 * <ol>
 *   <li><b>执行级挂载</b>：风 9m/s（&gt;8）触发 ADAPT_PATH，任务尾被 Dubins
 *       改写 → 周期广播的 {@code MISSION_CURRENT.total} 增大（2Hz，抗单包丢失）。</li>
 *   <li><b>failsafe 仲裁</b>：执行级挂载期间注入电池临界故障 → 周期
 *       {@code HEARTBEAT.custom_mode} 变为 RTL（1Hz，抗单包丢失），证明
 *       FailsafeController 在真实损伤链路下仍抢占 AI 执行级。</li>
 * </ol>
 * 时延上界 = 顾问周期 1s + 链路单向 ~45ms + 广播周期 + CI 余量，取宽松上界
 * （证明有界、不挂死，而非精确性能数）。
 */
@DisplayName("AI 执行级：真实损伤 UDP 链路下的挂载时延与 failsafe 仲裁")
class AutonomyExecRealLinkValidationTest {

    private static final int AUTOPILOT_COMP = 1;
    /** 风 9m/s 触发 ADAPT_PATH 的场景偏移（秒），留出上传/ARM/启动余量。 */
    private static final int WIND_ONSET_S = 8;
    /** 电池临界故障偏移（秒），在 ADAPT_PATH 已挂载之后注入。 */
    private static final int BATT_FAULT_ONSET_S = 14;
    /** 顾问 1Hz + 链路 ~45ms + 广播周期 + CI 余量。 */
    private static final long ACTION_BOUND_MS = 3_000;
    /** 本场默认坐标（SimConfig.defaults：深圳大学城）。 */
    private static final double HOME_LAT = 22.5907;
    private static final double HOME_LON = 113.9345;

    /** 预约一个空闲端口给 link-sim 桥（绑定即取号，随即释放）。 */
    private static int reservePort() throws Exception {
        try (DatagramSocket s = new DatagramSocket()) {
            return s.getLocalPort();
        }
    }

    /** 在守护线程里跑 link-sim 桥（真实 UDP 套接字 + lte 损伤）。 */
    private static Thread startBridge(int proxyPort, int dronePort) {
        Thread t = new Thread(() -> {
            try {
                LinkSimMain.main(new String[]{
                        "--profile", "lte",
                        "--port", String.valueOf(proxyPort),
                        "--drone-ip", "127.0.0.1",
                        "--drone-port", String.valueOf(dronePort)});
            } catch (Exception e) {
                throw new IllegalStateException("link-sim bridge failed", e);
            }
        }, "link-sim-bridge");
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Test
    @DisplayName("ADAPT_PATH 经损伤链路挂载：任务尾改写（total 增大）在时延上界内可见")
    void aiExecutionEngagesThroughImpairedLink() throws Exception {
        runScenario("wind:" + WIND_ONSET_S + ":9999:9", false);
    }

    @Test
    @DisplayName("电池临界经损伤链路抢占 ADAPT_PATH：HEARTBEAT 转 RTL 模式在时延上界内可见")
    void failsafeArbitrationHoldsThroughImpairedLink() throws Exception {
        runScenario("wind:" + WIND_ONSET_S + ":9999:9,battery-fault:" + BATT_FAULT_ONSET_S, true);
    }

    private void runScenario(String scenario, boolean expectFailsafePreempt) throws Exception {
        int proxyPort = reservePort();
        SimConfig config = SimConfig.parse(new String[]{
                "--port=0", "--autonomy-exec",
                "--gcs-host", "127.0.0.1:" + proxyPort,
                "--scenario", scenario});
        long bootMs = System.currentTimeMillis();
        try (VirtualDrone drone = new VirtualDrone(config);
             DatagramSocket gcs = new DatagramSocket()) {
            drone.start();
            int dronePort = drone.getLocalPort();
            startBridge(proxyPort, dronePort);
            InetAddress addr = InetAddress.getLoopbackAddress();
            int[] seq = {0};

            // 上传 Z 字形任务（3 航点，两个 90° 尖角）→ ARM → 启动，让车辆进入可执行态
            uploadMission(gcs, addr, proxyPort, seq, new double[][]{
                    {HOME_LAT + 120.0 / 111320.0, HOME_LON, 30},
                    {HOME_LAT + 120.0 / 111320.0,
                     HOME_LON + 120.0 / (111320.0 * Math.cos(Math.toRadians(HOME_LAT))), 30},
                    {HOME_LAT, HOME_LON + 120.0 / (111320.0 * Math.cos(Math.toRadians(HOME_LAT))), 30}});
            sendCommand(gcs, addr, proxyPort, seq,
                    MavEnums.MAV_CMD_COMPONENT_ARM_DISARM, 1, 0, 0, 0, 0, 0, 0);
            sendCommand(gcs, addr, proxyPort, seq,
                    MavEnums.MAV_CMD_MISSION_START, 0, 0, 0, 0, 0, 0, 0);

            long windOnsetMs = bootMs + WIND_ONSET_S * 1000L;
            // 1) ADAPT_PATH 挂载：风触发 → 任务尾改写 → MISSION_CURRENT.total 增大
            long engageAt = awaitMissionTotalGrowth(gcs, windOnsetMs);
            assertThat(engageAt - windOnsetMs)
                    .as("ADAPT_PATH 经损伤链路挂载时延应 < %dms（实测 %dms）",
                            ACTION_BOUND_MS, engageAt - windOnsetMs)
                    .isLessThan(ACTION_BOUND_MS);

            if (!expectFailsafePreempt) {
                return;
            }
            // 2) failsafe 仲裁：电池临界注入后，周期 HEARTBEAT 转 RTL 模式
            long battOnsetMs = bootMs + BATT_FAULT_ONSET_S * 1000L;
            long rtlAt = awaitRtlHeartbeat(gcs, battOnsetMs);
            assertThat(rtlAt - battOnsetMs)
                    .as("failsafe RTL 经损伤链路抢占时延应 < %dms（实测 %dms）",
                            ACTION_BOUND_MS, rtlAt - battOnsetMs)
                    .isLessThan(ACTION_BOUND_MS);
        }
    }

    /** 阻塞等到 MISSION_CURRENT.total 超过初始值（风触发任务尾改写）。 */
    private long awaitMissionTotalGrowth(DatagramSocket gcs, long onsetMs) throws Exception {
        int initial = -1;
        long deadline = onsetMs + ACTION_BOUND_MS + 2_000;
        while (System.currentTimeMillis() < deadline) {
            MissionCurrent mc = pollFrame(gcs, MissionCurrent.ID, MissionCurrent::decode);
            if (mc != null) {
                if (initial < 0) {
                    initial = mc.total;
                } else if (mc.total > initial) {
                    return System.currentTimeMillis();
                }
            }
        }
        throw new AssertionError("ADAPT_PATH 未在时延上界内挂载（MISSION_CURRENT.total 未增大）");
    }

    /** 阻塞等到 HEARTBEAT.custom_mode 等于 RTL 的 px4 导航态。 */
    private long awaitRtlHeartbeat(DatagramSocket gcs, long onsetMs) throws Exception {
        int rtlMode = FlightState.RTL.px4NavState();
        long deadline = onsetMs + ACTION_BOUND_MS + 2_000;
        while (System.currentTimeMillis() < deadline) {
            Heartbeat hb = pollFrame(gcs, Heartbeat.ID, Heartbeat::decode);
            if (hb != null && hb.customMode == rtlMode) {
                return System.currentTimeMillis();
            }
        }
        throw new AssertionError("failsafe RTL 未在时延上界内抢占（未见 HEARTBEAT.custom_mode=RTL）");
    }

    // ------------------------------------------------------------------
    // GCS 侧协议助手（模式来源：AdaptivePathExecutionTest；目标端口改为桥端口）
    // ------------------------------------------------------------------

    /**
     * 上传任务握手（COUNT → 逐项 REQUEST_INT/ITEM_INT → ACK）。
     *
     * <p>损伤链路会丢包，故按真实 GCS 行为重试：进度停滞超 2s 或 ACK
     * 丢失时重发 COUNT 重启会话，直到拿到 ACCEPTED ACK 或超时。
     */
    private void uploadMission(DatagramSocket gcs, InetAddress addr, int proxyPort,
                               int[] seq, double[][] latLonAlt) throws Exception {
        int len = latLonAlt.length;
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            send(gcs, addr, proxyPort, seq,
                    new MissionCountMsg(len, 1, AUTOPILOT_COMP, 0, 0));
            int sent = 0;
            long progressDeadline = System.currentTimeMillis() + 2_000;
            while (sent < len && System.currentTimeMillis() < progressDeadline) {
                MissionRequestInt req = awaitFrame(gcs, MissionRequestInt.ID,
                        MissionRequestInt::decode, progressDeadline);
                if (req == null) {
                    continue;
                }
                if (req.seq < len) {
                    double[] wp = latLonAlt[req.seq];
                    MissionItemInt item = new MissionItemInt(1, AUTOPILOT_COMP, req.seq,
                            MavEnums.MAV_FRAME_GLOBAL, MavEnums.MAV_CMD_NAV_WAYPOINT,
                            0, 1, 0f, 0f, 0f, 0f,
                            (int) Math.round(wp[0] * 1e7), (int) Math.round(wp[1] * 1e7),
                            (float) wp[2], 0);
                    send(gcs, addr, proxyPort, seq, item);
                    sent = req.seq + 1;
                    progressDeadline = System.currentTimeMillis() + 2_000;
                }
            }
            if (sent < len) {
                continue; // 会话停滞，重发 COUNT 重启
            }
            MissionAckMsg ack = awaitFrame(gcs, MissionAckMsg.ID,
                    MissionAckMsg::decode, System.currentTimeMillis() + 2_000);
            if (ack != null && ack.type == MavEnums.MAV_MISSION_ACCEPTED) {
                return;
            }
            // ACK 丢失：重传整个会话
        }
        throw new AssertionError("任务上传未在损伤链路下完成（20s）");
    }

    /** 发命令并等待 ACCEPTED 的 ACK；丢包时重发命令（ARM 幂等）。 */
    private void sendCommand(DatagramSocket gcs, InetAddress addr, int proxyPort,
                             int[] seq, int cmd, float... params) throws Exception {
        long deadline = System.currentTimeMillis() + 12_000;
        while (System.currentTimeMillis() < deadline) {
            send(gcs, addr, proxyPort, seq, new CommandLong(1, AUTOPILOT_COMP, cmd, 0,
                    params[0], params[1], params[2], params[3], params[4], params[5], params[6]));
            CommandAck ack = awaitFrame(gcs, CommandAck.ID, CommandAck::decode,
                    System.currentTimeMillis() + 1_500);
            if (ack != null && ack.result == MavEnums.MAV_RESULT_ACCEPTED) {
                return;
            }
        }
        throw new AssertionError("命令 " + cmd + " 未在损伤链路下拿到 ACCEPTED（12s）");
    }

    private void send(DatagramSocket gcs, InetAddress addr, int proxyPort,
                      int[] seq, io.aerofleet.mavlink.messages.MavlinkMessage msg) throws Exception {
        byte[] frame = msg.toFrame(VirtualDrone.GCS_SYSID, AUTOPILOT_COMP, seq[0]++).encodeV2();
        gcs.send(new DatagramPacket(frame, frame.length, addr, proxyPort));
    }

    /** 阻塞等到指定 msgId 的帧；deadlineMs 前返回解码值，否则 null。 */
    private <T> T awaitFrame(DatagramSocket gcs, int msgId,
                             java.util.function.Function<MavlinkFrame, T> decoder,
                             long deadlineMs) throws Exception {
        while (System.currentTimeMillis() < deadlineMs) {
            T decoded = pollFrame(gcs, msgId, decoder);
            if (decoded != null) {
                return decoded;
            }
        }
        return null;
    }

    /** 非阻塞收一帧：匹配 msgId 则解码返回，否则返回 null（心跳等噪音帧直接跳过）。 */
    private <T> T pollFrame(DatagramSocket gcs, int msgId,
                            java.util.function.Function<MavlinkFrame, T> decoder) throws Exception {
        gcs.setSoTimeout(200);
        byte[] buf = new byte[512];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        try {
            gcs.receive(p);
        } catch (java.net.SocketTimeoutException e) {
            return null;
        }
        MavlinkFrame frame;
        try {
            frame = MavlinkFrame.decodeV2(java.util.Arrays.copyOf(p.getData(), p.getLength()));
        } catch (Exception e) {
            return null;   // 坏帧丢弃，继续扫描
        }
        return frame.getMessageId() == msgId ? decoder.apply(frame) : null;
    }
}
