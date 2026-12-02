package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.orch.FleetCommandSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M9 编排引擎云端宿主（PR2/PR3b-3）单测：
 * <ul>
 *   <li>开关关闭（默认）时行为零变化：不产生 enginePlanId；</li>
 *   <li>开启时：引擎计划被创建、五阶段状态/覆盖率/连通率投影回既有 plan Map；</li>
 *   <li>abort 同步中止引擎计划并做最后一次投影；</li>
 *   <li>机队快照来自 DeviceRegistry（只读端口）；</li>
 *   <li>执行端口由宿主实现（本测试注入 no-op sink，验证投影与开关语义）。</li>
 * </ul>
 */
@DisplayName("EmergencyOrchEngineService M9 云端宿主 (PR2)")
class EmergencyOrchEngineServiceTest {

    private final ApplicationEventPublisher noopPublisher = event -> { };

    /** 本测试关注投影/开关语义，不关心执行面：执行端口用 no-op（拒绝部署、只吞记录）。 */
    private static final FleetCommandSink NOOP_SINK = new FleetCommandSink() {
        @Override
        public boolean reposition(int droneId, double targetLat, double targetLon,
                                  double targetAlt, String missionRef) {
            return false;
        }

        @Override
        public void recordPayload(int droneId, int cellType, int relayRole, int txPower,
                                  String missionRef) {
            // no-op
        }
    };

    private DeviceRegistry registryWithDrones() {
        DeviceRegistry registry = new DeviceRegistry();
        for (int sysid : new int[]{101, 102, 103}) {
            DroneSnapshot s = registry.registerIfAbsent(sysid);
            s.online = true;
            s.battery = 60 + (sysid - 100);
            s.lat = 45.0 + (sysid - 101) * 0.001;
            s.lon = -73.0 - (sysid - 101) * 0.001;
        }
        return registry;
    }

    private EmergencyOrchService newService(EmergencyOrchEngineService engineService) {
        EmergencyOrchService svc = new EmergencyOrchService(null, noopPublisher);
        svc.engineService = engineService;
        return svc;
    }

    @Test
    @DisplayName("引擎关闭（默认）：不创建引擎计划，台账行为不变")
    void disabledLeavesPlanUnchanged() {
        EmergencyOrchEngineService engine =
                new EmergencyOrchEngineService(registryWithDrones(), NOOP_SINK, false);
        EmergencyOrchService svc = newService(engine);

        long planId = svc.start(0, 450000000, -730000000, 2000, List.of(101, 102));

        Map<String, Object> plan = svc.getPlan(planId);
        assertThat(plan).isNotNull();
        assertThat(plan.get("enginePlanId")).isNull();
        assertThat(plan.get("phase")).isEqualTo(0);
        assertThat(engine.startForPlan(plan, 0, 0, 0, 100, List.of(1), null)).isFalse();
        assertThat(engine.trackedPlanCount()).isZero();
    }

    @Test
    @DisplayName("引擎开启：五阶段推进并投影回 plan Map（覆盖率/连通率/状态）")
    void enabledProjectsEnginePhases() {
        EmergencyOrchEngineService engine =
                new EmergencyOrchEngineService(registryWithDrones(), NOOP_SINK, true);
        EmergencyOrchService svc = newService(engine);

        long planId = svc.start(0, 450000000, -730000000, 2000, List.of(101, 102, 103));
        assertThat(engine.awaitIdle(5000)).isTrue();

        Map<String, Object> plan = svc.getPlan(planId);
        assertThat(plan.get("enginePlanId")).isNotNull();
        // 阶段 0→2 同步完成，阶段 3 RUNNING；阶段 4 未开始
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> phases = (List<Map<String, Object>>) plan.get("phases");
        assertThat(phases).hasSize(5);
        assertThat(phases.get(0).get("status")).isEqualTo("COMPLETED");
        assertThat(phases.get(1).get("status")).isEqualTo("COMPLETED");
        assertThat(phases.get(2).get("status")).isEqualTo("COMPLETED");
        assertThat(phases.get(3).get("status")).isEqualTo("RUNNING");
        assertThat(phases.get(4).get("status")).isEqualTo("PENDING");
        // 覆盖率来自覆盖优化；connectRate 在 PR4 起投影 **host 实时观测的机队在线率**
        // （不再投影引擎内置的占位 100%，也不再把「有观测」误判成「无观测」）——
        // 本用例三机全在线 → 100。online 比例的负向情形见 lostDroneTriggersSelfHealingProjection。
        assertThat(((Number) plan.get("coverageRate")).intValue()).isGreaterThan(0);
        assertThat(((Number) plan.get("connectRate")).intValue()).isEqualTo(100);
        assertThat(plan.get("phase")).isEqualTo(3);
        assertThat(plan.get("phaseStatus")).isEqualTo(1); // RUNNING

        // 进度端点读到的是同一份 Map（防御性拷贝，不改变形状）
        Map<String, Object> progress = svc.getProgress(planId);
        assertThat(progress.get("phases")).isEqualTo(plan.get("phases"));
    }

    @Test
    @DisplayName("abort：同步中止引擎计划并投影 ABORTED，跟踪表被清理")
    void abortStopsEnginePlan() {
        EmergencyOrchEngineService engine =
                new EmergencyOrchEngineService(registryWithDrones(), NOOP_SINK, true);
        EmergencyOrchService svc = newService(engine);

        long planId = svc.start(0, 450000000, -730000000, 2000, List.of(101, 102));
        assertThat(engine.awaitIdle(5000)).isTrue();
        assertThat(engine.trackedPlanCount()).isEqualTo(1);

        assertThat(svc.abort(planId)).isTrue();
        assertThat(engine.trackedPlanCount()).isZero();

        Map<String, Object> plan = svc.getPlan(planId);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> phases = (List<Map<String, Object>>) plan.get("phases");
        // 当前阶段（持续服务）被引擎置为 ABORTED
        assertThat(phases.get(3).get("status")).isEqualTo("ABORTED");
        assertThat(plan.get("status")).isEqualTo("ABORTED");
    }

    @Test
    @DisplayName("tick：ABORTED 后不再复活为 RUNNING（投影不回写运行态）")
    void tickDoesNotResurrectAbortedPlan() {
        EmergencyOrchEngineService engine =
                new EmergencyOrchEngineService(registryWithDrones(), NOOP_SINK, true);
        EmergencyOrchService svc = newService(engine);

        long planId = svc.start(0, 450000000, -730000000, 2000, List.of(101, 102));
        assertThat(engine.awaitIdle(5000)).isTrue();
        assertThat(svc.abort(planId)).isTrue();

        engine.tick();

        Map<String, Object> plan = svc.getPlan(planId);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> phases = (List<Map<String, Object>>) plan.get("phases");
        assertThat(phases.get(3).get("status")).isEqualTo("ABORTED");
        assertThat(plan.get("status")).isEqualTo("ABORTED");
        assertThat(engine.trackedPlanCount()).isZero();
    }

    @Test
    @DisplayName("租户硬过滤：plan 租户只看得到自己的机队（端口快照 1/2）")
    void fleetSnapshotIsTenantFiltered() {
        DeviceRegistry registry = new DeviceRegistry();
        DroneSnapshot own = registry.registerIfAbsent(201);
        own.online = true;
        own.battery = 80;
        own.lat = 45.0;
        own.lon = -73.0;
        own.tenantId = 7;
        DroneSnapshot other = registry.registerIfAbsent(202);
        other.online = true;
        other.battery = 80;
        other.lat = 45.001;
        other.lon = -73.001;
        other.tenantId = 8;

        EmergencyOrchEngineService engine = new EmergencyOrchEngineService(registry, NOOP_SINK, true);
        EmergencyOrchService svc = newService(engine);

        Integer previous = TenantContext.getTenantId();
        TenantContext.setTenantId(7);
        long planId;
        try {
            planId = svc.start(0, 450000000, -730000000, 2000, List.of(201, 202));
        } finally {
            TenantContext.setTenantId(previous);
        }
        assertThat(engine.awaitIdle(5000)).isTrue();

        assertThat(engine.engineEvents(planId))
                .anyMatch(e -> e.contains("fleetSnapshot drones=1/2"));
    }

    @Test
    @DisplayName("机队快照缺失/位置未知：引擎回退占位默认值，计划仍推进")
    void unknownFleetStillProgresses() {
        EmergencyOrchEngineService engine = new EmergencyOrchEngineService(
                new DeviceRegistry(), NOOP_SINK, true);
        EmergencyOrchService svc = newService(engine);

        long planId = svc.start(0, 450000000, -730000000, 2000, List.of(999, 1000));
        assertThat(engine.awaitIdle(5000)).isTrue();

        Map<String, Object> plan = svc.getPlan(planId);
        assertThat(plan.get("enginePlanId")).isNotNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> phases = (List<Map<String, Object>>) plan.get("phases");
        assertThat(phases.get(1).get("status")).isEqualTo("COMPLETED");
        assertThat(((Number) plan.get("coverageRate")).intValue()).isGreaterThan(0);
    }

    @Test
    @DisplayName("投影：connectRate=机队在线率观测；engineDeployments 来自部署方案（PR4）")
    void projectsOnlineRateAndDeployments() {
        EmergencyOrchEngineService engine =
                new EmergencyOrchEngineService(registryWithDrones(), NOOP_SINK, true);
        EmergencyOrchService svc = newService(engine);

        long planId = svc.start(0, 450000000, -730000000, 2000, List.of(101, 102, 103));
        assertThat(engine.awaitIdle(5000)).isTrue();
        engine.tick();

        Map<String, Object> plan = svc.getPlan(planId);
        assertThat(((Number) plan.get("connectRate")).intValue()).isEqualTo(100);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> deployments =
                (List<Map<String, Object>>) plan.get("engineDeployments");
        assertThat(deployments).isNotEmpty();
        assertThat(deployments.get(0)).containsKeys("droneId", "targetLat", "targetLon",
                "targetAlt", "cellType", "relayRole", "txPower");
    }

    @Test
    @DisplayName("自愈闭环：服务中丢机 → phase4 重规划，connectRate=50，部署方案收缩（PR4）")
    void lostDroneTriggersSelfHealingProjection() {
        DeviceRegistry registry = registryWithDrones();
        EmergencyOrchEngineService engine =
                new EmergencyOrchEngineService(registry, NOOP_SINK, true);
        EmergencyOrchService svc = newService(engine);

        long planId = svc.start(0, 450000000, -730000000, 2000, List.of(101, 102));
        assertThat(engine.awaitIdle(5000)).isTrue();

        engine.tick(); // 记录 seenOnline（101/102 均在线）
        registry.get(102).online = false;
        engine.tick(); // 检测丢机 → onDroneLost → phase4 重规划
        engine.tick(); // 再投影一次

        Map<String, Object> plan = svc.getPlan(planId);
        assertThat(((Number) plan.get("phase")).intValue()).isEqualTo(4);
        assertThat(((Number) plan.get("connectRate")).intValue()).isEqualTo(50);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> deployments =
                (List<Map<String, Object>>) plan.get("engineDeployments");
        assertThat(deployments).hasSize(1);
        assertThat(((Number) deployments.get(0).get("droneId")).intValue()).isEqualTo(101);
        assertThat(engine.engineEvents(planId))
                .anyMatch(e -> e.contains("SelfHealing decision="));
    }
}
