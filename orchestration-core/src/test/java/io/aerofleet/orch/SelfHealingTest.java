package io.aerofleet.orch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OrchestrationEngine 自愈闭环单测（PR4）。
 * <p>
 * 钉住：持续服务阶段丢机 → phase3 完成、phase4 重规划；覆盖下降 ≥ 阈值走
 * FULL_REPLAN（经执行端口逐机请求部署），&lt; 阈值走 MESH_SELF_HEAL（不重发位置变更）；
 * 无状态端口/无可用成员时跳过且不伪造重构；非持续服务阶段不误触发。
 */
@DisplayName("OrchestrationEngine 自愈闭环 (M9/PR4)")
class SelfHealingTest {

    private static OrchestrationConfig enabledConfig() {
        return new OrchestrationConfig(
                true, 10, 50, 30000L, 30, 15, 3,
                500.0, 100.0, 3, 2000.0, 0.10);
    }

    /** 小步长/单跳半径：覆盖依赖多机协同，丢机后覆盖率显著下降（触发 FULL_REPLAN）。 */
    private static OrchestrationConfig tightConfig() {
        return new OrchestrationConfig(
                true, 10, 50, 30000L, 30, 15, 3,
                500.0, 100.0, 3, 200.0, 0.10);
    }

    private static List<Integer> ids(int n) {
        Integer[] arr = new Integer[n];
        for (int i = 0; i < n; i++) {
            arr[i] = 100 + i;
        }
        return Arrays.asList(arr);
    }

    private static List<DroneInfo> fleet(int n) {
        Set<Integer> cells = new HashSet<>(Arrays.asList(1, 2));
        List<DroneInfo> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new DroneInfo(100 + i, 80,
                    45.0000 + i * 0.0002, -73.0000 - i * 0.0002, cells));
        }
        return out;
    }

    /** 指定成员组成的机队（模拟丢机后的可用集合）。 */
    private static List<DroneInfo> fleetOf(int... droneIds) {
        Set<Integer> cells = new HashSet<>(Arrays.asList(1, 2));
        List<DroneInfo> out = new ArrayList<>();
        for (int id : droneIds) {
            int i = id - 100;
            out.add(new DroneInfo(id, 80,
                    45.0000 + i * 0.0002, -73.0000 - i * 0.0002, cells));
        }
        return out;
    }

    /** 可变机队状态（模拟丢机后的可用集合）。 */
    private static final class MutableFleet implements FleetStateProvider {
        List<DroneInfo> current = new ArrayList<>();

        @Override
        public List<DroneInfo> snapshot(List<Integer> droneIds) {
            List<DroneInfo> out = new ArrayList<>();
            for (DroneInfo info : current) {
                if (droneIds.contains(info.droneId)) {
                    out.add(info);
                }
            }
            return out;
        }
    }

    private static final class RecordingSink implements FleetCommandSink {
        final List<String> repositions = new ArrayList<>();

        @Override
        public boolean reposition(int droneId, double targetLat, double targetLon,
                                  double targetAlt, String missionRef) {
            repositions.add(droneId + "@" + missionRef);
            return true;
        }

        @Override
        public void recordPayload(int droneId, int cellType, int relayRole, int txPower,
                                  String missionRef) {
            // no-op
        }
    }

    @Test
    @DisplayName("丢机（覆盖下降大）→ phase4 FULL_REPLAN：剩余成员逐机重发部署请求")
    void lostDroneTriggersFullReplan() {
        MutableFleet fleet = new MutableFleet();
        fleet.current = fleetOf(100, 101, 102);
        RecordingSink sink = new RecordingSink();
        OrchestrationEngine engine = new OrchestrationEngine(
                tightConfig(), null, null, null, null, fleet, sink);

        long planId = engine.startOrchestration(0, 450000000, -730000000, 6000, ids(3));
        OrchestrationPlan plan = engine.getPlan(planId);
        int deployedAtStart = sink.repositions.size();
        assertThat(deployedAtStart).isPositive();
        assertThat(plan.getCurrentPhase()).isEqualTo(OrchestrationPhase.CONTINUOUS_SERVICE);

        // 丢 1 机（剩 2），触发自愈
        fleet.current = fleetOf(101, 102);
        engine.onDroneLost(100);

        assertThat(plan.getCurrentPhase()).isEqualTo(OrchestrationPhase.SELF_HEALING);
        assertThat(plan.getPhaseState(4).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        assertThat(plan.getEventLog())
                .anyMatch(e -> e.contains("SelfHealing decision=FULL_REPLAN"));
        assertThat(sink.repositions.size()).isGreaterThan(deployedAtStart);
        // 重规划只针对仍可用成员
        for (String call : sink.repositions.subList(deployedAtStart, sink.repositions.size())) {
            assertThat(call).doesNotStartWith("100@");
        }
    }

    @Test
    @DisplayName("丢机（覆盖下降小）→ MESH_SELF_HEAL：不重发位置变更")
    void smallCoverageDeclineSelfHealsWithoutReposition() {
        int droneCount = 20;
        MutableFleet fleet = new MutableFleet();
        fleet.current = fleet(droneCount);
        RecordingSink sink = new RecordingSink();
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, fleet, sink);

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000,
                ids(droneCount));
        OrchestrationPlan plan = engine.getPlan(planId);
        int deployedAtStart = sink.repositions.size();

        List<DroneInfo> afterLoss = new ArrayList<>();
        for (DroneInfo info : fleet.current) {
            if (info.droneId != 100) {
                afterLoss.add(info);
            }
        }
        fleet.current = afterLoss;
        engine.onDroneLost(100);

        assertThat(plan.getPhaseState(4).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        assertThat(plan.getEventLog())
                .anyMatch(e -> e.contains("SelfHealing decision=MESH_SELF_HEAL"));
        assertThat(sink.repositions).hasSize(deployedAtStart);
    }

    @Test
    @DisplayName("无状态端口：自愈跳过且不伪造重构（phase4 仍收口）")
    void noFleetProviderSkipsHealing() {
        RecordingSink sink = new RecordingSink();
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, null, sink);

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000, ids(3));
        OrchestrationPlan plan = engine.getPlan(planId);
        int deployedAtStart = sink.repositions.size();

        engine.onDroneLost(100);

        assertThat(plan.getPhaseState(4).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        assertThat(plan.getEventLog())
                .anyMatch(e -> e.contains("SelfHealing skipped (fleetStateProvider=null)"));
        assertThat(sink.repositions).hasSize(deployedAtStart);
    }

    @Test
    @DisplayName("非持续服务阶段丢机：不触发 phase3→4 过渡")
    void lostOutsideContinuousServiceDoesNotTransition() {
        MutableFleet fleet = new MutableFleet();
        fleet.current = fleet(2);
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, fleet, null);

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000, ids(2));
        OrchestrationPlan plan = engine.getPlan(planId);
        engine.abortOrchestration(planId);

        engine.onDroneLost(100);

        assertThat(plan.getCurrentPhase()).isEqualTo(OrchestrationPhase.CONTINUOUS_SERVICE);
        assertThat(plan.getPhaseState(4).getStatus())
                .isNotEqualTo(OrchestrationState.Status.COMPLETED);
    }
}
