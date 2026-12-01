package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M9 编排引擎云端宿主（PR2）单测：
 * <ul>
 *   <li>开关关闭（默认）时行为零变化：不产生 enginePlanId；</li>
 *   <li>开启时：引擎计划被创建、五阶段状态/覆盖率/连通率投影回既有 plan Map；</li>
 *   <li>abort 同步中止引擎计划并做最后一次投影；</li>
 *   <li>机队快照来自 DeviceRegistry（只读端口）。</li>
 * </ul>
 * 注意：本服务结构上不持有任何命令下发组件——「零飞控命令」由依赖面保证。
 */
@DisplayName("EmergencyOrchEngineService M9 云端宿主 (PR2)")
class EmergencyOrchEngineServiceTest {

    private final ApplicationEventPublisher noopPublisher = event -> { };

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
                new EmergencyOrchEngineService(registryWithDrones(), false);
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
                new EmergencyOrchEngineService(registryWithDrones(), true);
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
        // 覆盖率来自覆盖优化；连通率为引擎当前口径（命中部署阶段时 100）
        assertThat(((Number) plan.get("coverageRate")).intValue()).isGreaterThan(0);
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
                new EmergencyOrchEngineService(registryWithDrones(), true);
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
    @DisplayName("机队快照缺失/位置未知：引擎回退占位默认值，计划仍推进")
    void unknownFleetStillProgresses() {
        EmergencyOrchEngineService engine = new EmergencyOrchEngineService(
                new DeviceRegistry(), true);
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
}
