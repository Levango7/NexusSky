package io.aerofleet.orch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FleetStateProvider（机队状态端口）单测：验证覆盖规划优先使用宿主注入的
 * 真实机队快照，未注入/空快照时回退占位默认值（既有行为不变）。
 */
@DisplayName("FleetStateProvider 机队状态端口 (M9)")
class FleetStateProviderTest {

    private static OrchestrationConfig enabledConfig() {
        return new OrchestrationConfig(
                true, 10, 50, 30000L, 30, 15, 3,
                500.0, 100.0, 3, 2000.0, 10.0);
    }

    private static DroneInfo drone(int id, int battery, double lat, double lon) {
        Set<Integer> cells = new HashSet<>();
        cells.add(1);
        cells.add(2);
        return new DroneInfo(id, battery, lat, lon, cells);
    }

    @Test
    @DisplayName("注入端口：覆盖规划使用宿主快照（校验调用参数与部署数量）")
    void usesInjectedFleetSnapshot() {
        AtomicReference<List<Integer>> seenIds = new AtomicReference<>();
        FleetStateProvider provider = ids -> {
            seenIds.set(new ArrayList<>(ids));
            return List.of(drone(101, 90, 45.0, -73.0), drone(102, 55, 45.01, -73.01));
        };
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, provider);

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000,
                List.of(101, 102));

        assertThat(seenIds.get()).containsExactly(101, 102);
        OrchestrationPlan plan = engine.getPlan(planId);
        assertThat(plan).isNotNull();
        // 阶段 0→2 同步完成，阶段 3 进入持续服务（不立即 complete）
        assertThat(plan.getPhaseState(0).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        assertThat(plan.getPhaseState(1).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        assertThat(plan.getPhaseState(2).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        assertThat(plan.getPhaseState(3).getStatus())
                .isEqualTo(OrchestrationState.Status.RUNNING);
        // 部署由覆盖优化器按需选取，数量 ≤ 参与机数；此处钉「非空且来自快照机」
        DeploymentPlan deployment = (DeploymentPlan) plan.getDeploymentPlan();
        assertThat(deployment).isNotNull();
        assertThat(deployment.getDeployments()).isNotEmpty();
        assertThat(deployment.getDeployments().get(0).droneId).isIn(101, 102);
        assertThat(plan.getEventLog()).anyMatch(e -> e.contains("fleetSnapshot drones=2/2"));
    }

    @Test
    @DisplayName("端口返回空快照：回退占位默认值（不中断编排）")
    void fallsBackWhenSnapshotEmpty() {
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null, ids -> List.of());

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000,
                List.of(1, 2, 3));

        OrchestrationPlan plan = engine.getPlan(planId);
        assertThat(plan).isNotNull();
        assertThat(plan.getPhaseState(1).getStatus())
                .isEqualTo(OrchestrationState.Status.COMPLETED);
        DeploymentPlan deployment = (DeploymentPlan) plan.getDeploymentPlan();
        assertThat(deployment).isNotNull();
        assertThat(deployment.getDeployments()).isNotEmpty();
        // 空快照回退：事件里不应出现 fleetSnapshot（用的是占位默认值）
        assertThat(plan.getEventLog()).noneMatch(e -> e.contains("fleetSnapshot"));
    }

    @Test
    @DisplayName("端口只返回部分机（如离线/未知）：部署按实际可用机数")
    void usesPartialSnapshot() {
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null,
                ids -> List.of(drone(1, 80, 45.0, -73.0)));

        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000,
                List.of(1, 2, 3));

        DeploymentPlan deployment = (DeploymentPlan) engine.getPlan(planId).getDeploymentPlan();
        assertThat(deployment.getDeployments()).isNotEmpty();
        // 只有 1 号机在执行端口快照里，部署也只能来自它
        assertThat(deployment.getDeployments().get(0).droneId).isEqualTo(1);
    }

    @Test
    @DisplayName("未注入端口（5 参构造器）：行为与迁移前一致")
    void legacyConstructorStillWorks() {
        OrchestrationEngine engine = new OrchestrationEngine(
                enabledConfig(), null, null, null, null);
        long planId = engine.startOrchestration(0, 450000000, -730000000, 2000, List.of(1, 2));
        DeploymentPlan deployment = (DeploymentPlan) engine.getPlan(planId).getDeploymentPlan();
        assertThat(deployment.getDeployments()).isNotEmpty();
    }
}
