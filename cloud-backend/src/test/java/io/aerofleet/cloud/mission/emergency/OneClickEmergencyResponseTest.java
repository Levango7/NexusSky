package io.aerofleet.cloud.mission.emergency;

import io.aerofleet.cloud.api.service.EmergencyOrchService;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link OneClickEmergencyResponse} 一键应急响应单测。
 * <p>
 * 覆盖不同事件类型的预设研判、自动部署、完整一键流程、编排启动等。
 */
@DisplayName("OneClickEmergencyResponse 一键应急响应")
class OneClickEmergencyResponseTest {

    private EmergencyCommandWorkflow workflow;
    private EmergencyOrchService orchService;
    private OneClickEmergencyResponse oneClick;
    private DeviceRegistry registry;
    private final ApplicationEventPublisher noopPublisher = event -> { };

    @BeforeEach
    void setUp() {
        workflow = new EmergencyCommandWorkflow();
        orchService = new EmergencyOrchService(null, noopPublisher);
        registry = new DeviceRegistry();
        for (int i = 1; i <= 12; i++) {
            registry.registerIfAbsent(i);
        }
        oneClick = new OneClickEmergencyResponse(workflow, orchService, registry);
    }

    private static EmergencyCommand commandFor(EmergencyCommand.IncidentType type) {
        return new EmergencyCommand(
                null, type, EmergencyCommand.Severity.CRITICAL,
                new EmergencyCommand.Location(39.9, 116.3, 50.0),
                "test", "reporter", "13800000000", System.currentTimeMillis());
    }

    private EmergencyCommand createCommand(EmergencyCommand.IncidentType type) {
        return workflow.createCommand(commandFor(type));
    }

    @Test
    @DisplayName("execute 火灾事件一键响应成功")
    void executeFire() {
        EmergencyCommand cmd = createCommand(EmergencyCommand.IncidentType.FIRE);
        EmergencyCommand result = oneClick.execute(cmd.getId());
        assertThat(result).isNotNull();
        assertThat(result.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.EXECUTING);
        assertThat(result.getAssessmentResult()).isNotNull().isNotEmpty();
        assertThat(result.getDeploymentPlan()).isNotNull();
        assertThat(result.getAssignedDrones()).isNotEmpty();
        assertThat(result.getExecutionLog()).isNotEmpty();
    }

    @Test
    @DisplayName("execute 地震事件一键响应成功")
    void executeEarthquake() {
        EmergencyCommand cmd = createCommand(EmergencyCommand.IncidentType.EARTHQUAKE);
        EmergencyCommand result = oneClick.execute(cmd.getId());
        assertThat(result).isNotNull();
        assertThat(result.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.EXECUTING);
        // 地震预设 12 架无人机
        assertThat(result.getAssignedDrones()).hasSize(12);
    }

    @Test
    @DisplayName("execute 命令不存在返回 null")
    void executeNotFound() {
        assertThat(oneClick.execute("nonexistent")).isNull();
    }

    @Test
    @DisplayName("编排启动失败：标 FAILED，不进入 EXECUTING，不记录 plan -1 started")
    void executeOrchestrationFailureMarksFailed() {
        EmergencyOrchService failing = mock(EmergencyOrchService.class);
        when(failing.start(anyInt(), anyInt(), anyInt(), anyInt(), anyList()))
                .thenThrow(new RuntimeException("orchestration down"));
        OneClickEmergencyResponse failingOneClick =
                new OneClickEmergencyResponse(workflow, failing, registry);
        EmergencyCommand cmd = createCommand(EmergencyCommand.IncidentType.FIRE);

        EmergencyCommand result = failingOneClick.execute(cmd.getId());

        assertThat(result).isNotNull();
        assertThat(result.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.FAILED);
        assertThat(workflow.getCommand(cmd.getId()).getCurrentPhase())
                .isEqualTo(EmergencyCommandPhase.FAILED);
        assertThat(result.getPhaseHistory())
                .noneMatch(t -> t.getToPhase() == EmergencyCommandPhase.EXECUTING);
        assertThat(result.getExecutionLog()).anyMatch(line -> line.contains("orchestration failed"));
        assertThat(result.getExecutionLog()).noneMatch(line -> line.contains("plan -1 started"));
    }

    @Test
    @DisplayName("presetAssess 根据事件类型生成研判结果")
    void presetAssessGeneratesResult() {
        EmergencyCommand cmd = createCommand(EmergencyCommand.IncidentType.FIRE);
        EmergencyCommand assessed = oneClick.presetAssess(cmd);
        assertThat(assessed).isNotNull();
        assertThat(assessed.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.ASSESSED);
        assertThat(assessed.getAssessmentResult()).contains("火灾");
        assertThat(assessed.getAssessmentResult()).contains("无人机");
    }

    @Test
    @DisplayName("presetAssess 不同事件类型生成不同研判")
    void presetAssessDifferentTypes() {
        EmergencyCommand fire = createCommand(EmergencyCommand.IncidentType.FIRE);
        EmergencyCommand earthquake = createCommand(EmergencyCommand.IncidentType.EARTHQUAKE);

        oneClick.presetAssess(fire);
        oneClick.presetAssess(earthquake);

        assertThat(workflow.getCommand(fire.getId()).getAssessmentResult())
                .isNotEqualTo(workflow.getCommand(earthquake.getId()).getAssessmentResult());
    }

    @Test
    @DisplayName("autoDeploy 分配无人机并生成部署计划")
    void autoDeployAssignsDrones() {
        EmergencyCommand cmd = createCommand(EmergencyCommand.IncidentType.FIRE);
        oneClick.presetAssess(cmd);
        EmergencyCommand deployed = oneClick.autoDeploy(cmd);
        assertThat(deployed).isNotNull();
        assertThat(deployed.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.DEPLOYED);
        assertThat(deployed.getAssignedDrones()).isNotEmpty();
        assertThat(deployed.getDeploymentPlan()).isNotNull();
        assertThat(deployed.getDeploymentPlan().getPlanName()).contains("fire");
    }

    @Test
    @DisplayName("autoDeploy 地震事件分配 12 架无人机")
    void autoDeployEarthquakeDrones() {
        EmergencyCommand cmd = createCommand(EmergencyCommand.IncidentType.EARTHQUAKE);
        oneClick.presetAssess(cmd);
        EmergencyCommand deployed = oneClick.autoDeploy(cmd);
        assertThat(deployed.getAssignedDrones()).hasSize(12);
        assertThat(deployed.getAssignedDrones()).contains(1, 6, 12);
    }

    @Test
    @DisplayName("autoDeploy 只使用当前租户可见的在线设备")
    void autoDeployUsesOnlyVisibleOnlineDrones() {
        DeviceRegistry tenantRegistry = new DeviceRegistry();
        for (int i = 1; i <= 12; i++) {
            tenantRegistry.registerIfAbsent(i);
        }
        for (int i = 1; i <= 6; i++) {
            tenantRegistry.assignTenant(i, 7);
        }
        for (int i = 7; i <= 12; i++) {
            tenantRegistry.assignTenant(i, 8);
        }
        TenantContext.setTenantId(7);
        try {
            EmergencyCommandWorkflow tenantWorkflow = new EmergencyCommandWorkflow();
            OneClickEmergencyResponse tenantOneClick =
                    new OneClickEmergencyResponse(tenantWorkflow, orchService, tenantRegistry);
            EmergencyCommand cmd = tenantWorkflow.createCommand(
                    commandFor(EmergencyCommand.IncidentType.FIRE));
            tenantOneClick.presetAssess(cmd);

            EmergencyCommand deployed = tenantOneClick.autoDeploy(cmd);

            assertThat(deployed.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.DEPLOYED);
            assertThat(deployed.getAssignedDrones()).containsExactly(1, 2, 3, 4, 5, 6);
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    @DisplayName("无在线可见设备时转 FAILED，不伪造“1..N 架次”，也不启动编排")
    void autoDeployFailsWhenNoOnlineDrones() {
        DeviceRegistry none = new DeviceRegistry();
        none.registerIfAbsent(1).online = false;
        EmergencyOrchService orchMock = mock(EmergencyOrchService.class);
        EmergencyCommandWorkflow localWorkflow = new EmergencyCommandWorkflow();
        OneClickEmergencyResponse localOneClick =
                new OneClickEmergencyResponse(localWorkflow, orchMock, none);
        EmergencyCommand cmd = localWorkflow.createCommand(
                commandFor(EmergencyCommand.IncidentType.FIRE));

        EmergencyCommand result = localOneClick.execute(cmd.getId());

        assertThat(result).isNotNull();
        assertThat(result.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.FAILED);
        assertThat(result.getAssignedDrones()).isEmpty();
        assertThat(result.getExecutionLog())
                .anyMatch(line -> line.contains("no online drones"));
        assertThat(result.getPhaseHistory())
                .noneMatch(t -> t.getToPhase() == EmergencyCommandPhase.EXECUTING);
        verifyNoInteractions(orchMock);
    }

    @Test
    @DisplayName("在线设备少于预设时按实际可用数量降级部署，不用离线和虚构设备凑数")
    void autoDeployDegradesToAvailableOnlineDrones() {
        DeviceRegistry partial = new DeviceRegistry();
        for (int i = 1; i <= 3; i++) {
            partial.registerIfAbsent(i);
        }
        DroneSnapshot offline = partial.registerIfAbsent(4);
        offline.online = false;
        EmergencyCommandWorkflow localWorkflow = new EmergencyCommandWorkflow();
        OneClickEmergencyResponse localOneClick =
                new OneClickEmergencyResponse(localWorkflow, orchService, partial);
        EmergencyCommand cmd = localWorkflow.createCommand(
                commandFor(EmergencyCommand.IncidentType.FIRE));
        localOneClick.presetAssess(cmd);

        EmergencyCommand result = localOneClick.autoDeploy(cmd);

        assertThat(result.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.DEPLOYED);
        assertThat(result.getAssignedDrones()).containsExactly(1, 2, 3);
        assertThat(result.getExecutionLog())
                .anyMatch(line -> line.contains("degraded deployment: assigned 3 of 6"));
    }

    @Test
    @DisplayName("autoDeploy 优先选距事发点更近的在线机，而不是最小 sysid")
    void autoDeployPrefersNearerDrone() {
        DeviceRegistry local = new DeviceRegistry();
        for (int i = 1; i <= 7; i++) {
            DroneSnapshot far = local.registerIfAbsent(i);
            far.battery = 80;
            far.lat = 39.9 + (8 - i) * 0.1;   // 1 号最远，7 号最近
            far.lon = 116.3;
        }
        DroneSnapshot near = local.registerIfAbsent(8);
        near.battery = 80;
        near.lat = 39.9001;
        near.lon = 116.3001;
        EmergencyCommandWorkflow localWorkflow = new EmergencyCommandWorkflow();
        OneClickEmergencyResponse localOneClick =
                new OneClickEmergencyResponse(localWorkflow, orchService, local);
        EmergencyCommand cmd = localWorkflow.createCommand(
                commandFor(EmergencyCommand.IncidentType.FIRE));
        localOneClick.presetAssess(cmd);

        EmergencyCommand result = localOneClick.autoDeploy(cmd);

        // 火灾预设 6 架：最近的 8 号必须入选，最远的 1 号必须落选。
        assertThat(result.getAssignedDrones()).contains(8).doesNotContain(1);
    }

    @Test
    @DisplayName("autoDeploy 跳过电量明显不足的在线机")
    void autoDeploySkipsLowBattery() {
        DeviceRegistry local = new DeviceRegistry();
        DroneSnapshot low = local.registerIfAbsent(1);
        low.battery = 5;
        low.lat = 39.9;
        low.lon = 116.3;
        for (int i = 2; i <= 7; i++) {
            DroneSnapshot ok = local.registerIfAbsent(i);
            ok.battery = 80;
            ok.lat = 39.9;
            ok.lon = 116.3;
        }
        EmergencyCommandWorkflow localWorkflow = new EmergencyCommandWorkflow();
        OneClickEmergencyResponse localOneClick =
                new OneClickEmergencyResponse(localWorkflow, orchService, local);
        EmergencyCommand cmd = localWorkflow.createCommand(
                commandFor(EmergencyCommand.IncidentType.FIRE));
        localOneClick.presetAssess(cmd);

        EmergencyCommand result = localOneClick.autoDeploy(cmd);

        assertThat(result.getAssignedDrones()).containsExactly(2, 3, 4, 5, 6, 7);
    }

    @Test
    @DisplayName("全部电量低于门限时仍按电量降序降级使用，不空手失败")
    void autoDeployFallsBackWhenAllBatteriesLow() {
        DeviceRegistry local = new DeviceRegistry();
        for (int i = 1; i <= 6; i++) {
            DroneSnapshot low = local.registerIfAbsent(i);
            low.battery = 5;
            low.lat = 39.9;
            low.lon = 116.3;
        }
        DroneSnapshot best = local.registerIfAbsent(7);
        best.battery = 15;
        best.lat = 39.9;
        best.lon = 116.3;
        EmergencyCommandWorkflow localWorkflow = new EmergencyCommandWorkflow();
        OneClickEmergencyResponse localOneClick =
                new OneClickEmergencyResponse(localWorkflow, orchService, local);
        EmergencyCommand cmd = localWorkflow.createCommand(
                commandFor(EmergencyCommand.IncidentType.FIRE));
        localOneClick.presetAssess(cmd);

        EmergencyCommand result = localOneClick.autoDeploy(cmd);

        assertThat(result.getCurrentPhase()).isEqualTo(EmergencyCommandPhase.DEPLOYED);
        assertThat(result.getAssignedDrones()).containsExactly(7, 1, 2, 3, 4, 5);
    }

    @Test
    @DisplayName("位置未知的在线机排在已知位置之后，但不会被直接排除")
    void autoDeployPutsUnknownPositionLast() {
        DeviceRegistry local = new DeviceRegistry();
        for (int i = 1; i <= 6; i++) {
            DroneSnapshot known = local.registerIfAbsent(i);
            known.battery = 80;
            known.lat = 39.9 + i * 0.01;
            known.lon = 116.3;
        }
        DroneSnapshot unknown = local.registerIfAbsent(7);
        unknown.battery = 80;   // lat/lon 保持 NaN
        EmergencyCommandWorkflow localWorkflow = new EmergencyCommandWorkflow();
        OneClickEmergencyResponse localOneClick =
                new OneClickEmergencyResponse(localWorkflow, orchService, local);
        EmergencyCommand cmd = localWorkflow.createCommand(
                commandFor(EmergencyCommand.IncidentType.FIRE));
        localOneClick.presetAssess(cmd);

        EmergencyCommand result = localOneClick.autoDeploy(cmd);

        assertThat(result.getAssignedDrones()).containsExactly(1, 2, 3, 4, 5, 6)
                .doesNotContain(7);
    }

    @Test
    @DisplayName("presetFor 每种事件类型都有预设方案")
    void presetForAllTypes() {
        for (EmergencyCommand.IncidentType type : EmergencyCommand.IncidentType.values()) {
            OneClickEmergencyResponse.PresetPlan preset = OneClickEmergencyResponse.presetFor(type);
            assertThat(preset.assessment).isNotEmpty();
            assertThat(preset.strategy).isNotEmpty();
            assertThat(preset.droneCount).isPositive();
            assertThat(preset.radius).isPositive();
            assertThat(preset.estimatedDurationMin).isPositive();
            assertThat(preset.communicationRelay).isNotEmpty();
        }
    }

    @Test
    @DisplayName("execute 完整流程阶段历史记录 3 次转移")
    void executeHistorySize() {
        EmergencyCommand cmd = createCommand(EmergencyCommand.IncidentType.FIRE);
        oneClick.execute(cmd.getId());
        EmergencyCommand result = workflow.getCommand(cmd.getId());
        // assess + deploy + startExecution = 3 次转移
        assertThat(result.getPhaseHistory()).hasSize(3);
        assertThat(result.getPhaseHistory().get(0).getToPhase()).isEqualTo(EmergencyCommandPhase.ASSESSED);
        assertThat(result.getPhaseHistory().get(1).getToPhase()).isEqualTo(EmergencyCommandPhase.DEPLOYED);
        assertThat(result.getPhaseHistory().get(2).getToPhase()).isEqualTo(EmergencyCommandPhase.EXECUTING);
    }
}
