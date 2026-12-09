package io.aerofleet.cloud.gateway;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.Heartbeat;
import io.aerofleet.mavlink.messages.MavlinkMessage;
import io.aerofleet.mavlink.security.MavlinkSignatureConfig;
import io.aerofleet.mavlink.security.MavlinkSigner;
import io.aerofleet.mavlink.security.MavlinkSignerFactory;
import io.aerofleet.mavlink.security.SigningKeyManager;
import io.aerofleet.mavlink.security.TimestampTracker;
import io.aerofleet.cloud.telemetry.PendingAcks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 出站签名的**时间戳策略**回归（评审报告阶段 0-3）。
 *
 * <h2>被钉住的缺陷</h2>
 *
 * {@code UdpGateway#signFrame} 是后端**唯一**的生产签名路径，它此前用
 * {@code MavlinkSigner.currentSigningTimestamp()}（墙钟毫秒）取时间戳。
 * 墙钟分辨率是 1ms = 100 tick，同一毫秒内发出的多帧（心跳 + 命令 + 任务）会拿到
 * <b>相同</b>的时间戳；而官方接收端（pymavlink {@code check_signature} 的
 * {@code timestamp <= last} 即拒）会把它们整批判为重放丢弃。
 *
 * <p>协议层早就用对了——{@code MavlinkMessage#toFrame(..., signer)} 走的是
 * {@code MavlinkSigner#nextTimestamp}（每帧 +1）。本类把后端这条路径也钉到同一口径。
 *
 * <h2>本类证明的不变式</h2>
 *
 * ① 出站签名帧的时间戳<b>严格递增</b>（同一毫秒内连发也不撞）；
 * ② 出站取时间戳走的确实是 {@code nextTimestamp}（用 spy 直接计数，不靠时序推断）。
 */
@DisplayName("UdpGateway: 出站签名的时间戳必须逐帧递增（官方口径）")
class UdpGatewayOutboundSigningTimestampTest {

    private static final String SECRET = "outbound-ts-secret-key";

    private TelemetryIngestService ingest;
    private UdpGateway gateway;
    private DatagramSocket drone;
    private int gatewayPort;
    private int dronePort;

    /** 记录 {@code nextTimestamp} 调用次数的签名器（其余行为完全委托父类）。 */
    private static final class SpySigner extends MavlinkSigner {
        final AtomicInteger nextTimestampCalls = new AtomicInteger();

        SpySigner(String key, int linkId) {
            super(true, key, linkId, true);
        }

        @Override
        public long nextTimestamp(int linkId, int sysid, int componentId) {
            nextTimestampCalls.incrementAndGet();
            return super.nextTimestamp(linkId, sysid, componentId);
        }
    }

    /** 让工厂始终返回 spy（否则工厂按口令缓存自己的实例，spy 用不上）。 */
    private static final class SpyFactory extends MavlinkSignerFactory {
        private final MavlinkSigner spy;

        SpyFactory(SigningKeyManager km, boolean rejectUnsigned, MavlinkSigner spy) {
            super(km, rejectUnsigned);
            this.spy = spy;
        }

        @Override
        public MavlinkSigner signerFor(SigningKeyManager.KeyEntry entry) {
            return spy;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        ingest = mock(TelemetryIngestService.class);
        PendingAcks pendings = mock(PendingAcks.class);
        drone = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        dronePort = drone.getLocalPort();
        gatewayPort = ephemeralPort();

        gateway = new UdpGateway(gatewayPort, "127.0.0.1", dronePort, "", "127.0.0.1",
                false, 1000, ingest, pendings);

        MavlinkSignatureConfig cfg = new MavlinkSignatureConfig();
        cfg.setEnabled(true);
        cfg.setRejectUnsigned(true);
        cfg.setSecretKey(SECRET);
        SigningKeyManager km = new SigningKeyManager(SECRET);
        SpySigner spy = new SpySigner(SECRET, 0);

        inject(gateway, "signatureConfig", cfg);
        inject(gateway, "signingKeyManager", km);
        inject(gateway, "signerFactory", new SpyFactory(km, true, spy));
        inject(gateway, "timestampTracker", new TimestampTracker());
        this.spy = spy;
    }

    private SpySigner spy;

    @AfterEach
    void tearDown() {
        if (gateway != null) {
            gateway.shutdown();
        }
        if (drone != null) {
            drone.close();
        }
    }

    private static int ephemeralPort() throws Exception {
        try (DatagramSocket probe = new DatagramSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static void inject(UdpGateway gw, String field, Object value) throws Exception {
        Field f = UdpGateway.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(gw, value);
    }

    /** 模拟机载实例发一个签名心跳（让网关学到到它的路由）。 */
    private void droneSaysSignedHeartbeat(int sysid, int seq) throws Exception {
        MavlinkSigner droneSigner = new MavlinkSigner(true, SECRET, 0, true);
        byte[] data = new Heartbeat(0, 2, 6, 0, MavEnums.MAV_STATE_ACTIVE)
                .toFrame(sysid, 1, seq, droneSigner).encodeV2();
        drone.send(new DatagramPacket(data, data.length,
                new InetSocketAddress("127.0.0.1", gatewayPort)));
        Thread.sleep(200);   // 等网关摄入并学到路由
    }

    private byte[] receiveOutbound() throws Exception {
        drone.setSoTimeout(2000);
        byte[] buf = new byte[512];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        drone.receive(p);
        return java.util.Arrays.copyOf(p.getData(), p.getLength());
    }

    /**
     * 收一帧**本测试发出**的帧。
     *
     * <p>网关还会周期性地往机载地址发签名心跳（discovery/heartbeatLoop），它们与本测试
     * 的帧混在同一个 socket 里；靠 payload 首个字节（custom_mode 的低字节）区分，
     * 只认本测试自己打的标记，避免读到心跳误判。
     */
    private MavlinkFrame receiveOwnFrame() throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            byte[] raw = receiveOutbound();
            MavlinkFrame frame = MavlinkFrame.decodeV2(raw);
            if (frame.getPayloadLength() > 0 && frame.getPayload()[0] == (byte) 0xA5) {
                return frame;
            }
        }
        throw new AssertionError("3 秒内没有收到本测试发出的帧");
    }

    @Test
    @DisplayName("1. 出站签名帧走 nextTimestamp（不是墙钟）")
    void outboundUsesNextTimestamp() throws Exception {
        droneSaysSignedHeartbeat(42, 0);
        int before = spy.nextTimestampCalls.get();

        gateway.send(42, gcsHeartbeatFrame(0));

        assertThat(spy.nextTimestampCalls.get())
                .as("出站签名必须调用 nextTimestamp 取时间戳（墙钟取法已被移除）")
                .isEqualTo(before + 1);
    }

    @Test
    @DisplayName("2. 连续多帧出站：时间戳严格递增，无重复（官方接收端才不会判重放）")
    void outboundTimestampsStrictlyIncrease() throws Exception {
        droneSaysSignedHeartbeat(42, 0);

        int frames = 16;
        long[] timestamps = new long[frames];
        for (int i = 0; i < frames; i++) {
            gateway.send(42, gcsHeartbeatFrame(i));
            MavlinkFrame frame = receiveOwnFrame();
            assertThat(frame.isSigned()).as("出站帧必须带签名").isTrue();
            timestamps[i] = frame.getTimestamp();
        }

        for (int i = 1; i < frames; i++) {
            assertThat(timestamps[i])
                    .as("第 %d 帧的时间戳必须严格大于上一帧（同一毫秒内也不许撞）", i)
                    .isGreaterThan(timestamps[i - 1]);
        }
    }

    /** GCS 心跳帧（未签名，由网关的发送路径补签名）。custom_mode 低字节 0xA5 作本测试的标记。 */
    private MavlinkFrame gcsHeartbeatFrame(int seq) {
        return new Heartbeat(0xA5A5A5A5, 6, 8, 0, MavEnums.MAV_STATE_ACTIVE)
                .toFrame(UdpGateway.GCS_SYSID, UdpGateway.GCS_COMPID, seq);
    }
}
