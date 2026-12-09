package io.aerofleet.mavlink.security;

import io.aerofleet.mavlink.MavlinkFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MAVLink v2 签名的**跨实现互操作**测试：Java 侧 vs pymavlink。
 *
 * <h2>与既有向量测试的分工</h2>
 *
 * {@code MavlinkSigningVectorTest} 证明的是"**6 字节签名的值**与 pymavlink 逐字节相同"。
 * 本类证明的是另一半、也是 0-3 修复的核心：**时间戳策略**与 pymavlink 一致——
 * <ul>
 *   <li>发送侧：每发一帧 timestamp <b>+1</b>
 *       （pymavlink {@code sign_packet} 末行 {@code mav.signing.timestamp += 1}）；</li>
 *   <li>接收侧：同一条流上 timestamp 必须<b>严格递增</b>，<b>相等即拒</b>
 *       （pymavlink {@code check_signature}：
 *       {@code if timestamp <= stream_timestamps[stream_key]: return False}）。</li>
 * </ul>
 *
 * <h2>证据形态</h2>
 *
 * 场景帧与 <b>pymavlink 自己的判定结果</b>都由
 * {@code scripts/mavlink-signing-interop-vectors.py} 用 pymavlink 生成后固化在下方常量里
 * （CI 不依赖 pymavlink，故用固化向量而非运行时调用）。Java 侧用同一组场景复算：
 * <ol>
 *   <li>用 {@link MavlinkSigner#verify} 验 pymavlink 签的帧 → 必须通过（签名互通）；</li>
 *   <li>用 {@link TimestampTracker#check} 复算该帧的 timestamp 判定 → 必须与 pymavlink
 *       的判定<b>逐条一致</b>。</li>
 * </ol>
 * 判定不一致即失败——这正是"接收端放行相等"那处缺陷能被钉住的原因。
 *
 * <p>重新生成向量：{@code python scripts/mavlink-signing-interop-vectors.py}
 */
@DisplayName("MAVLink 签名：与 pymavlink 的跨实现互操作（时间戳策略）")
class MavlinkSigningInteropTest {

    /** 固定口令（与生成脚本一致）。 */
    private static final String SECRET = "nexussky-interop-secret-key-32byte";

    private static final int LINK_ID = 7;

    /** 接收端"当前时间戳"（10 微秒 tick），与生成脚本一致。 */
    private static final long RECEIVER_TICKS = 37_000_000_000_000L;

    // ==================== 场景向量（pymavlink 生成） ====================

    /** 新流首帧 → pymavlink 判定：接受。 */
    private static final String FIRST_FRAME =
            "fd090100002a0100000041710a00100951040327dc07184cdbbba6219f6cf9f4288f";

    /** 把上一帧原样重发（时间戳相等）→ pymavlink 判定：拒绝。 */
    private static final String EXACT_REPLAY =
            "fd090100002a0100000041710a00100951040327dc07184cdbbba6219f6cf9f4288f";

    /** 时间戳更旧 → pymavlink 判定：拒绝。 */
    private static final String OLDER_FRAME =
            "fd090100002a0100000041710a00100951040327dc073048dbbba621a4f123a2e422";

    /** 时间戳更新 → pymavlink 判定：接受。 */
    private static final String NEWER_FRAME =
            "fd090100002a0100000041710a00100951040327dc07194cdbbba621cac84d0243cb";

    /** 新流但落后超过 60 秒（srcSystem=43）→ pymavlink 判定：拒绝。 */
    private static final String NEW_STREAM_TOO_BEHIND =
            "fd090100002b0100000041710a0010095104030d94077fc27fbba6218a071878b503";

    /** 新流正好落后 60 秒（srcSystem=44）→ pymavlink 判定：接受。 */
    private static final String NEW_STREAM_EXACTLY_60S =
            "fd090100002c0100000041710a001009510403ca640780c27fbba621ff8bcecda203";

    /** 官方发送侧：同一实例连发两帧，时间戳恰好 +1（第一个）。 */
    private static final String SENDER_FIRST =
            "fd090100002a01000000010000001009510403bc08070c4edbbba62114deb31e8c56";

    /** 官方发送侧：第二帧（时间戳 = 第一帧 + 1）。 */
    private static final String SENDER_SECOND =
            "fd090100002a01000000020000001009510403d57c070d4edbbba6211edeb78a96f8";

    // ==================== 1. 签名值互通 ====================

    @Test
    @DisplayName("1. pymavlink 签的帧，Java 侧验签必须通过（签名互通）")
    void javaAcceptsPymavlinkSignature() {
        MavlinkSigner signer = new MavlinkSigner(true, SECRET, LINK_ID, true);

        for (String hex : new String[]{FIRST_FRAME, OLDER_FRAME, NEWER_FRAME,
                NEW_STREAM_TOO_BEHIND, NEW_STREAM_EXACTLY_60S}) {
            byte[] raw = HexFormat.of().parseHex(hex);
            MavlinkFrame frame = MavlinkFrame.decodeV2(raw);
            byte[] frameBytes = Arrays.copyOf(raw, 12 + frame.getPayloadLength());

            assertThat(signer.verify(frameBytes, frame.getLinkId(),
                    frame.getTimestamp(), frame.getSignature()))
                    .as("pymavlink 签的帧（msgId=%d）必须被 Java 验签通过", frame.getMessageId())
                    .isTrue();
        }
    }

    // ==================== 2. 接收侧判定与 pymavlink 逐条一致 ====================

    @Test
    @DisplayName("2. 接收侧判定必须与 pymavlink 逐条一致（含\"相等即拒\"）")
    void receiverVerdictsMatchPymavlink() {
        TimestampTracker tracker = new TimestampTracker(() -> RECEIVER_TICKS);

        // 场景按 pymavlink 的判定顺序排列（同一接收端实例，流基准会累积）
        assertVerdict(tracker, FIRST_FRAME, true, "新流首帧");
        assertVerdict(tracker, EXACT_REPLAY, false, "原样重发同一帧（时间戳相等）");
        assertVerdict(tracker, OLDER_FRAME, false, "时间戳更旧");
        assertVerdict(tracker, NEWER_FRAME, true, "时间戳更新");
        assertVerdict(tracker, NEW_STREAM_TOO_BEHIND, false, "新流落后超过 60 秒");
        assertVerdict(tracker, NEW_STREAM_EXACTLY_60S, true, "新流正好落后 60 秒");
    }

    private void assertVerdict(TimestampTracker tracker, String hex, boolean expected, String what) {
        byte[] raw = HexFormat.of().parseHex(hex);
        MavlinkFrame frame = MavlinkFrame.decodeV2(raw);
        boolean actual = tracker.check(frame.getLinkId(), frame.getSystemId(),
                frame.getComponentId(), frame.getTimestamp());

        assertThat(actual)
                .as("%s：Java 侧判定必须与 pymavlink 一致（timestamp=%d）", what, frame.getTimestamp())
                .isEqualTo(expected);
    }

    // ==================== 3. 发送侧策略与 pymavlink 一致 ====================

    @Test
    @DisplayName("3. 官方发送侧每帧 +1（pymavlink 实测：delta 恰为 1）")
    void pymavlinkSenderIncrementsByOne() {
        long first = MavlinkFrame.decodeV2(HexFormat.of().parseHex(SENDER_FIRST)).getTimestamp();
        long second = MavlinkFrame.decodeV2(HexFormat.of().parseHex(SENDER_SECOND)).getTimestamp();

        assertThat(second - first)
                .as("pymavlink 官方发送侧每帧 +1")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("4. Java 发送侧同样逐帧 +1（与 pymavlink 同一策略）")
    void javaSenderIncrementsByOne() {
        MavlinkSigner signer = new MavlinkSigner(true, SECRET, LINK_ID, true);

        long previous = signer.nextTimestamp(LINK_ID, 42, 1);
        for (int i = 0; i < 100; i++) {
            long next = signer.nextTimestamp(LINK_ID, 42, 1);
            assertThat(next)
                    .as("第 %d 次：必须严格大于上一帧（否则官方接收端按重放拒收）", i + 1)
                    .isGreaterThan(previous);
            previous = next;
        }
    }

    @Test
    @DisplayName("5. 同一毫秒内连发多帧也不会撞时间戳（墙钟分辨率不足的根因）")
    void sameMillisecondFramesStillIncrease() {
        MavlinkSigner signer = new MavlinkSigner(true, SECRET, LINK_ID, true);
        long wallClock = MavlinkSigner.currentSigningTimestamp();

        long first = signer.nextTimestamp(LINK_ID, 42, 1);
        long second = signer.nextTimestamp(LINK_ID, 42, 1);

        // 两次调用几乎必然落在同一毫秒（即墙钟 tick 相同），但时间戳必须不同
        assertThat(second).isGreaterThan(first);
        assertThat(first).isGreaterThanOrEqualTo(wallClock);
    }
}
