package io.aerofleet.orch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OrchestrationEngine 机队执行端口单测（PR3b-3）。
 * <p>
 * 钉住：阶段 2 按部署方案逐机请求 reposition + recordPayload；missionRef 带 planId；
 * sink 拒绝/异常只记台账、不使阶段失败；sink=null 时保持迁移前行为（仅记录）。
 */
@DisplayName("OrchestrationEngine 机队执行端口 (M9/PR3b-3)")
class FleetCommandSinkTest {

    private static OrchestrationConfig enabledConfig() {
        return new OrchestrationConfig(
                true, 10, 50, 30000L, 30, 15, 3,
                500.0, 100.0, 3, 2000.0, 10.0);
    }

    private static List<Integer> drones(int n) {
        Integer[] arr = new Integer[n];
        for (int i = 0; i < n; i++) {
            arr[i] = 100 + i;
        }
        return Arrays.asList(arr);
    }

    /** 记录型 sink（accept 可切换，可注入单机异常）。 */
    private static final class RecordingSink implements FleetCommandSink {
        final List<String> repositions = new ArrayList<>();
        final List<String> payloads = new ArrayList<>();
        boolean accept = true;
        boolean throwOnFirst = false;
        private boolean thrown;

        @Override
        public boolean reposition(int droneId, double targetLat, double targetLon,
                                  double targetAlt, String missionRef) {
            if (throwOnFirst && !thrown) {
                thrown = true;
                throw new IllegalStateException("boom");
            }
            repositions.add(droneId + "@" + missionRef + ":" + targetLat + "," + targetLon
                    + "," + targetAlt);
            return accept;
        }

        @Override
        public void recordPayload(int droneId, int cellType, int relayRole, int txPower,
                                  String missionRef) {
            payloads.add(droneId + "@" + missionRef + ":" + cellType + "/" + relayRole
                    + "/" + txPower);
        }
    }

    private static DeploymentPlan deploymentPlanOf(OrchestrationEngine engine, long planId) {
        Object raw = engine.getPlan(planId).getDeploymentPlan();
        return raw instanceof DeploymentPlan dp ? dp : null;
    }

    @Test
    @DisplayName("阶段 2：按部署方案逐机请求部署 + 记录载荷（missionRef=orch-plan:id）")
    void phaseTwoRequestsPerDeployment() {
        RecordingSink sink = new RecordingSink();
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, null, sink);

        long planId = engine.startOrchestration(3, 450000000, -730000000, 2000, drones(3));

        DeploymentPlan plan = deploymentPlanOf(engine, planId);
        assertThat(plan).isNotNull();
        assertThat(sink.repositions).hasSize(plan.getDeployments().size());
        assertThat(sink.payloads).hasSize(plan.getDeployments().size());
        assertThat(sink.repositions.get(0)).contains("@orch-plan:" + planId + ":");
        assertThat(sink.payloads.get(0)).contains("@orch-plan:" + planId + ":");
        assertThat(engine.getPlan(planId).getPhaseState(2).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
    }

    @Test
    @DisplayName("sink=null：阶段 2 保持迁移前行为（不请求部署，仍 COMPLETED）")
    void nullSinkKeepsLegacyBehavior() {
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, null, null);

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000, drones(2));

        assertThat(engine.getPlan(planId).getPhaseState(2).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
    }

    @Test
    @DisplayName("sink 拒绝（非空中机/审批队列满）：阶段不失败，accepted 计数反映在台账")
    void rejectedRequestsDoNotFailPhase() {
        RecordingSink sink = new RecordingSink();
        sink.accept = false;
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, null, sink);

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000, drones(2));

        assertThat(engine.getPlan(planId).getPhaseState(2).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        assertThat(sink.repositions).isNotEmpty();
    }

    @Test
    @DisplayName("sink 单机异常：隔离该机，其余成员仍收到请求，阶段仍完成")
    void sinkExceptionIsolatedPerDrone() {
        RecordingSink sink = new RecordingSink();
        sink.throwOnFirst = true;
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, null, sink);

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000, drones(3));

        assertThat(engine.getPlan(planId).getPhaseState(2).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        // 第一笔请求抛异常被隔离；其余部署请求照常到达 sink（单部署方案下允许 0）
        DeploymentPlan plan = deploymentPlanOf(engine, planId);
        assertThat(plan).isNotNull();
        if (plan.getDeployments().size() >= 2) {
            assertThat(sink.repositions).hasSize(plan.getDeployments().size() - 1);
        }
    }
}
