package io.aerofleet.sim;

import io.aerofleet.sim.ai.FusedDecision;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 执行级验证 harness（证据积累，不翻 {@code --autonomy-exec} 默认）。
 *
 * <p><b>为什么需要它</b>：{@code --autonomy-exec} 执行级默认关闭
 * （GAPS §三：默认开启前需「完整真实飞行场景验证（多故障注入 +
 * 执行级响应时间测量）」与「FailsafeController 优先级仲裁在真实
 * 链路下的时延验证」）。本 harness 把三件套——{@link FailsafeController}
 * （应急链路）、{@link AutonomyAdvisor}（1Hz 评估 + 变化沿回调）与
 * {@link AutonomyExecutor}（门控执行）——在<b>虚拟时钟</b>下组合，
 * 注入多类并发故障、测量执行级响应时延，为将来翻默认积累确定性
 * 证据。<b>本类不触碰 {@code SimConfig.autonomyExecEnabled} 默认值</b>
 * （那是产品决策，非本刀范围）。
 *
 * <p>时延口径（全虚拟、确定、无真实睡眠）：
 * <ul>
 *   <li>failsafe 响应时延 = 故障注入时刻 → {@code FailsafeController}
 *       触发 ENTER_RTL/ENTER_HOLD 的 tick 时刻。电池临界/GPS 丢失为
 *       即时触发（≤ 1 tick）；数据链丢失含 {@code LINK_LOSS_AFTER_MS}
 *       宽限（15s，宽限主导，非响应缺陷）。</li>
 *   <li>执行级响应时延 = 故障注入时刻 → {@link AutonomyExecutor}
 *       调用飞控原语的时刻。受 {@link AutonomyAdvisor#PERIOD_MS}（1Hz
 *       评估周期）分频约束，上界为周期 + 1 tick。</li>
 * </ul>
 */
class AutonomyExecutionValidationTest {

    /** VirtualDrone.tickOnce 周期（ms）。 */
    private static final long TICK_MS = 20L;
    private static final long BOOT_MS = 1_700_000_000_000L;

    /** 记录型飞控假实现：记录原语调用与虚拟时刻。 */
    private static final class RecordingControl implements AutonomyExecutor.FlightControl {
        private final Harness h;
        boolean enabled = true;
        FlightState state = FlightState.MISSION;
        final List<String> calls = new ArrayList<>();

        RecordingControl(Harness h) {
            this.h = h;
        }

        @Override
        public boolean autonomyExecEnabled() {
            return enabled;
        }

        @Override
        public boolean inExecutableState() {
            return state == FlightState.ARMED || state == FlightState.MISSION;
        }

        @Override
        public boolean failsafeActive() {
            return h.failsafe.linkFailActive() || h.failsafe.battFailActive()
                    || h.failsafe.gpsFailActive();
        }

        @Override
        public void engageRtl(String aiReason) {
            calls.add("engageRtl@" + h.nowMs + ":" + aiReason);
        }

        @Override
        public void adaptPath(String aiReason) {
            calls.add("adaptPath@" + h.nowMs + ":" + aiReason);
        }

        @Override
        public void setAvoidSpeedFactor(double factor) {
            calls.add("speed@" + h.nowMs + ":" + factor);
        }
    }

    /** 虚拟时钟驱动的三件套组合。 */
    private static final class Harness {
        long nowMs = BOOT_MS;
        final FailsafeController failsafe = FailsafeController.defaults(BOOT_MS);
        final RecordingControl control = new RecordingControl(this);
        final AutonomyExecutor executor = new AutonomyExecutor(control);
        final AutonomyAdvisor advisor = new AutonomyAdvisor(
                (sev, text) -> { }, (fused, snap) -> executor.onDecision(fused));
        long lastGcsRxMs = BOOT_MS;
        FlightState state = FlightState.MISSION;
        // 快照字段（故障注入面）
        int batteryPct = 100;
        boolean linkHealthy = true;
        boolean gpsHealthy = true;
        boolean obstacle = false;
        double wind = 0.0;
        FailsafeController.Action lastFailsafeAction = FailsafeController.Action.NONE;

        void tick() {
            nowMs += TICK_MS;
            FailsafeController.Action a = failsafe.evaluate(
                    state, lastGcsRxMs, nowMs, batteryPct, !gpsHealthy);
            lastFailsafeAction = a;
            AutonomyAdvisor.Snapshot snap = new AutonomyAdvisor.Snapshot(
                    batteryPct, linkHealthy, gpsHealthy,
                    30.0, 500.0, obstacle, obstacle ? 5.0 : Double.MAX_VALUE, wind);
            advisor.tick(nowMs, snap);
        }

        /** 推进到顾问下一次评估（变化沿）之后。 */
        void runUntilEdge() {
            long deadline = nowMs + AutonomyAdvisor.PERIOD_MS + TICK_MS;
            while (nowMs < deadline) {
                tick();
            }
        }
    }

    // ------------------------------------------------------------------
    // 1. 多故障注入：failsafe 优先级仲裁（电池临界 > 链路丢失 > GPS 丢失）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("多故障并发注入：电池临界 > 链路丢失 > GPS 丢失")
    void multiFaultInjectionFailsafePrecedence() {
        // 电池临界单独 → RTL
        Harness b = new Harness();
        b.state = FlightState.MISSION;
        b.batteryPct = 15;
        b.tick();
        assertEquals(FailsafeController.Action.ENTER_RTL, b.lastFailsafeAction);
        assertTrue(b.failsafe.battFailActive(), "电池临界应置位");

        // 链路丢失单独 → RTL
        Harness l = new Harness();
        l.state = FlightState.MISSION;
        l.lastGcsRxMs = BOOT_MS - 20_000;
        l.tick();
        assertEquals(FailsafeController.Action.ENTER_RTL, l.lastFailsafeAction);
        assertTrue(l.failsafe.linkFailActive(), "链路丢失应置位");

        // GPS 丢失单独 → HOLD
        Harness g = new Harness();
        g.state = FlightState.MISSION;
        g.gpsHealthy = false;
        g.tick();
        assertEquals(FailsafeController.Action.ENTER_HOLD, g.lastFailsafeAction);
        assertTrue(g.failsafe.gpsFailActive(), "GPS 丢失应置位");

        // 电池 + GPS → RTL（电池赢，非 HOLD）
        Harness bg = new Harness();
        bg.state = FlightState.MISSION;
        bg.batteryPct = 15;
        bg.gpsHealthy = false;
        bg.tick();
        assertEquals(FailsafeController.Action.ENTER_RTL, bg.lastFailsafeAction,
                "电池临界应压过 GPS 丢失");

        // 链路 + GPS → RTL（链路赢，非 HOLD）
        Harness lg = new Harness();
        lg.state = FlightState.MISSION;
        lg.lastGcsRxMs = BOOT_MS - 20_000;
        lg.gpsHealthy = false;
        lg.tick();
        assertEquals(FailsafeController.Action.ENTER_RTL, lg.lastFailsafeAction,
                "链路丢失应压过 GPS 丢失");

        // 电池 + 链路 → RTL，且电池短路使链路标志未置位（电池先评估）
        Harness bl = new Harness();
        bl.state = FlightState.MISSION;
        bl.batteryPct = 15;
        bl.lastGcsRxMs = BOOT_MS - 20_000;
        bl.tick();
        assertEquals(FailsafeController.Action.ENTER_RTL, bl.lastFailsafeAction);
        assertTrue(bl.failsafe.battFailActive(), "电池临界应置位");
        assertTrue(!bl.failsafe.linkFailActive(),
                "电池临界短路返回，链路标志不应置位——证明电池先评估");
    }

    // ------------------------------------------------------------------
    // 2. 执行级在 failsafe 激活期间让杆（不抢 RTL）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("failsafe 激活期间执行级让杆：不抢 RTL、复位限速")
    void executorYieldsWhileFailsafeActive() {
        Harness h = new Harness();
        h.batteryPct = 15;
        h.lastGcsRxMs = BOOT_MS - 20_000;
        h.gpsHealthy = false;
        h.tick(); // 触发 failsafe
        assertTrue(h.failsafe.battFailActive(), "failsafe 应已激活");
        // 直接喂一条 RTL 决策沿（模拟顾问在电池临界时产出 RTL）
        h.executor.onDecision(fused("RTL", "low battery"));
        assertTrue(h.control.calls.stream().noneMatch(c -> c.startsWith("engageRtl")),
                "failsafe 激活期间执行级不得抢 RTL");
        assertTrue(h.control.calls.stream().anyMatch(c -> c.startsWith("speed@") && c.endsWith(":1.0")),
                "failsafe 激活期间应复位限速 1.0");
    }

    // ------------------------------------------------------------------
    // 3. 执行级抢占正在执行的自主（AVOID 限速 → 电池临界 → 复位）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("执行级抢占：AVOID 限速后注入电池临界，限速复位且不抢 RTL")
    void failsafePreemptsExecutingAutonomy() {
        Harness h = new Harness();
        h.obstacle = true;                 // AVOID 决策沿 → 限速 0.5
        h.runUntilEdge();
        assertTrue(h.control.calls.stream().anyMatch(c -> c.endsWith(":0.5")),
                "AVOID 应先把限速压到 0.5");
        // 注入电池临界：主决策变为 RTL，顾问下一次评估产出 RTL 沿
        h.batteryPct = 15;
        h.lastGcsRxMs = BOOT_MS - 20_000;
        h.gpsHealthy = false;
        h.runUntilEdge();
        assertTrue(h.failsafe.battFailActive(), "failsafe 应已激活");
        // 执行级在 failsafe 期间让杆：复位限速，不抢 RTL
        assertTrue(h.control.calls.stream().noneMatch(c -> c.startsWith("engageRtl")),
                "failsafe 期间执行级不得抢 RTL");
        assertEquals(1.0, lastSpeed(h), "failsafe 期间限速应复位到 1.0");
    }

    // ------------------------------------------------------------------
    // 4. 执行级响应时延：故障注入 → 飞控原语调用，受 1Hz 顾问周期约束
    // ------------------------------------------------------------------

    @Test
    @DisplayName("执行级响应时延有界：≤ 顾问周期 + 1 tick")
    void executionResponseLatencyBoundedByAdvisoryCadence() {
        long bound = AutonomyAdvisor.PERIOD_MS + TICK_MS;
        List<Long> samples = new ArrayList<>();
        // 在一个顾问周期内取 5 个注入偏移（以 tick 为单位）
        long[] offTicks = {0, 12, 25, 37, 49};
        for (long offTicksVal : offTicks) {
            Harness h = new Harness();
            // 先推进到顾问完成一次评估（确立 NONE 基线）
            int evalsBefore = evalCount(h);
            while (evalCount(h) == evalsBefore) {
                h.tick();
            }
            long onset = h.nowMs + offTicksVal * TICK_MS;
            // 推进到注入偏移时刻
            while (h.nowMs < onset) {
                h.tick();
            }
            h.obstacle = true;
            // 推进到顾问下一次评估产出 AVOID 沿
            int evalsAtOnset = evalCount(h);
            while (evalCount(h) == evalsAtOnset) {
                h.tick();
            }
            Long execMs = h.control.calls.stream()
                    .filter(c -> c.startsWith("speed@") && c.endsWith(":0.5"))
                    .map(c -> Long.parseLong(c.substring(
                            "speed@".length(), c.indexOf(':'))))
                    .findFirst().orElse(null);
            assertTrue(execMs != null, "偏移 " + offTicksVal + " tick 应触发 AVOID 限速");
            long latency = execMs - onset;
            assertTrue(latency >= 0 && latency <= bound,
                    "偏移 " + offTicksVal + " tick：时延 " + latency + "ms 应 ∈ [0, " + bound + "]");
            samples.add(latency);
        }
        System.out.println("[autonomy-exec-validation] AVOID 执行级响应时延样本(ms)="
                + samples + " 上界=" + bound);
    }

    // ------------------------------------------------------------------
    // 5. failsafe 响应时延：电池临界 / GPS 丢失即时触发
    // ------------------------------------------------------------------

    @Test
    @DisplayName("failsafe 即时响应：电池临界与 GPS 丢失 ≤ 1 tick")
    void failsafeImmediateResponseLatency() {
        // 电池临界
        Harness h = new Harness();
        h.state = FlightState.MISSION;
        h.batteryPct = 15;
        long onset = h.nowMs;
        h.tick();
        assertEquals(FailsafeController.Action.ENTER_RTL, h.lastFailsafeAction);
        assertTrue(h.nowMs - onset <= TICK_MS,
                "电池临界响应时延应 ≤ 1 tick");

        // GPS 丢失
        Harness g = new Harness();
        g.state = FlightState.MISSION;
        g.gpsHealthy = false;
        onset = g.nowMs;
        g.tick();
        assertEquals(FailsafeController.Action.ENTER_HOLD, g.lastFailsafeAction);
        assertTrue(g.nowMs - onset <= TICK_MS,
                "GPS 丢失响应时延应 ≤ 1 tick");
    }

    // ------------------------------------------------------------------
    // 6. 数据链丢失时延 = 宽限 + 1 tick（宽限主导，非响应缺陷）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("数据链丢失时延 = LINK_LOSS_AFTER_MS 宽限 + ≤ 1 tick")
    void linkLossLatencyEqualsGracePlusTick() {
        Harness h = new Harness();
        h.state = FlightState.MISSION;
        long onset = h.nowMs;
        h.lastGcsRxMs = onset; // 链路在 onset 时刻断开
        // 推进到宽限之后的下一个 tick
        long target = onset + FailsafeThresholds.LINK_LOSS_AFTER_MS + TICK_MS;
        while (h.nowMs < target) {
            h.tick();
        }
        assertEquals(FailsafeController.Action.ENTER_RTL, h.lastFailsafeAction);
        long latency = h.nowMs - onset;
        assertTrue(latency >= FailsafeThresholds.LINK_LOSS_AFTER_MS
                && latency <= FailsafeThresholds.LINK_LOSS_AFTER_MS + 2 * TICK_MS,
                "链路丢失时延应 ≈ 宽限(15s) + 1 tick，实测 " + latency + "ms");
    }

    // ------------------------------------------------------------------
    // 7. failsafe 清除后自主恢复（重新注入 AVOID → 再次限速）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("failsafe 清除后执行级恢复：重新注入障碍再次限速")
    void autonomyResumesAfterFailsafeClears() {
        Harness h = new Harness();
        h.obstacle = true;
        h.runUntilEdge();
        assertTrue(h.control.calls.stream().anyMatch(c -> c.endsWith(":0.5")));
        // 注入一次 failsafe（电池临界）
        h.batteryPct = 15;
        h.lastGcsRxMs = BOOT_MS - 20_000;
        h.gpsHealthy = false;
        h.runUntilEdge();
        assertTrue(h.failsafe.battFailActive());
        // 清除 failsafe 并清除障碍（回到 NONE 基线）
        h.batteryPct = 100;
        h.lastGcsRxMs = h.nowMs;
        h.gpsHealthy = true;
        h.obstacle = false;
        h.runUntilEdge();
        assertTrue(!h.failsafe.battFailActive(), "failsafe 应已清除");
        // 重新注入障碍：执行级应再次限速 0.5
        int before = countSpeed(h);
        h.obstacle = true;
        h.runUntilEdge();
        assertTrue(countSpeed(h) > before,
                "failsafe 清除后应重新触发 AVOID 限速");
        assertEquals(0.5, lastSpeed(h), "恢复后限速应回到 0.5");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static int evalCount(Harness h) {
        return h.advisor.evaluationCount();
    }

    private static int countSpeed(Harness h) {
        return (int) h.control.calls.stream().filter(c -> c.startsWith("speed@")).count();
    }

    private static double lastSpeed(Harness h) {
        return h.control.calls.stream()
                .filter(c -> c.startsWith("speed@"))
                .mapToDouble(c -> Double.parseDouble(c.substring(c.indexOf(':') + 1)))
                .reduce((first, second) -> second).orElse(Double.NaN);
    }

    private static FusedDecision fused(String type, String reason) {
        io.aerofleet.sim.ai.DecisionResult primary =
                new io.aerofleet.sim.ai.DecisionResult(type, reason, 10.0, 0.9);
        return new FusedDecision(primary, new ArrayList<>(List.of(primary)),
                1.0, 1.0, 1.0, "test", null);
    }
}
