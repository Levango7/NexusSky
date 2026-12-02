package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.mavlink.enums.MavEnums;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ApprovedCommandDispatcher 单测（PR3b-2，批准即执行通道）。
 * <p>
 * 覆盖：执行已批准避障位置变更（使用申请单坐标）、租户/在线/armed/目标校验、
 * GUIDED 切换失败、命令被拒、非分发动作不抢（ARM_START_MISSION）、
 * 事件入队与扫描兜底。
 */
@ExtendWith(MockitoExtension.class)
class ApprovedCommandDispatcherTest {

    private static final int SYSID = 9;
    private static final int TENANT = 7;

    @Mock
    private DeviceRegistry registry;
    @Mock
    private DroneCommandService commands;

    private ApprovalService approvals;
    private ApprovedCommandDispatcher dispatcher;
    private DroneSnapshot snapshot;

    @BeforeEach
    void setUp() {
        approvals = new ApprovalService(300, 100, 3600, 604800);
        dispatcher = new ApprovedCommandDispatcher(approvals, registry, commands);
        snapshot = new DroneSnapshot(SYSID);
        snapshot.online = true;
        snapshot.armed = true;
        lenient().when(registry.get(SYSID)).thenReturn(snapshot);
        lenient().when(registry.tenantOf(SYSID)).thenReturn(TENANT);
        lenient().when(commands.ensureGuided(SYSID)).thenReturn(true);
        lenient().when(commands.command(anyInt(), anyInt(), anyFloat(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat())).thenReturn(0);
    }

    private Map<String, Object> target(double lat, double lon, double alt) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("lat", lat);
        params.put("lon", lon);
        params.put("alt", alt);
        params.put("directionDeg", 180.0);
        params.put("distanceM", 5.0);
        return params;
    }

    private ApprovalRequest approvedRequest(double lat, double lon, double alt) {
        ApprovalRequest request = approvals.submit(SYSID, "OBSTACLE_REPOSITION",
                "obstacle-avoidance", target(lat, lon, alt), TENANT);
        approvals.approve(request.getId(), "alice", "ok", "", TENANT);
        return request;
    }

    private static void awaitSettled(ApprovalRequest request) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && !request.isExecuted()) {
            Thread.sleep(20);
        }
    }

    @Test
    @DisplayName("执行：用申请单里审批人看到的坐标下发 DO_REPOSITION（先 ensureGuided）")
    void executesApprovedRepositionWithApprovedParams() {
        ApprovalRequest request = approvedRequest(45.0, -73.0, 50.0);

        dispatcher.execute(request.getId());

        verify(commands).ensureGuided(SYSID);
        verify(commands).command(eq(SYSID), eq(MavEnums.MAV_CMD_DO_REPOSITION),
                eq(0f), eq(0f), eq(0f), eq(0f), eq(45.0f), eq(-73.0f), eq(50.0f));
        assertThat(request.isExecuted()).isTrue();
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(request.getSettledAt()).isPositive();
    }

    @Test
    @DisplayName("复核：设备租户与申请单租户不一致 → FAILED，不下发")
    void rejectsTenantMismatch() {
        ApprovalRequest request = approvedRequest(45.0, -73.0, 50.0);
        lenient().when(registry.tenantOf(SYSID)).thenReturn(8);

        dispatcher.execute(request.getId());

        verify(commands, never()).ensureGuided(anyInt());
        verify(commands, never()).command(anyInt(), anyInt(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.getExecutionError()).contains("TENANT_MISMATCH");
    }

    @Test
    @DisplayName("复核：飞机离线 → FAILED，不下发")
    void rejectsOfflineDrone() {
        ApprovalRequest request = approvedRequest(45.0, -73.0, 50.0);
        snapshot.online = false;

        dispatcher.execute(request.getId());

        verify(commands, never()).ensureGuided(anyInt());
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.getExecutionError()).contains("DRONE_OFFLINE");
    }

    @Test
    @DisplayName("复核：未 armed（已落地）→ FAILED，不下发")
    void rejectsUnarmedDrone() {
        ApprovalRequest request = approvedRequest(45.0, -73.0, 50.0);
        snapshot.armed = false;

        dispatcher.execute(request.getId());

        verify(commands, never()).ensureGuided(anyInt());
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.getExecutionError()).contains("NOT_ARMED");
    }

    @Test
    @DisplayName("复核：目标参数非法 → FAILED，不下发")
    void rejectsInvalidTargetParams() {
        ApprovalRequest request = approvals.submit(SYSID, "OBSTACLE_REPOSITION",
                "obstacle-avoidance", Map.of("lat", 45.0), TENANT);
        approvals.approve(request.getId(), "alice", "", "", TENANT);

        dispatcher.execute(request.getId());

        verify(commands, never()).ensureGuided(anyInt());
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.getExecutionError()).contains("INVALID_TARGET");
    }

    @Test
    @DisplayName("复核：GUIDED 切换失败 → FAILED，不发送 DO_REPOSITION")
    void rejectsWhenGuidedSwitchFails() {
        ApprovalRequest request = approvedRequest(45.0, -73.0, 50.0);
        lenient().when(commands.ensureGuided(SYSID)).thenReturn(false);

        dispatcher.execute(request.getId());

        verify(commands, never()).command(anyInt(), anyInt(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.getExecutionError()).contains("GUIDED_SWITCH_FAILED");
    }

    @Test
    @DisplayName("复核：DO_REPOSITION 被拒（围栏/固件）→ FAILED，不记成功")
    void rejectsWhenCommandDenied() {
        ApprovalRequest request = approvedRequest(45.0, -73.0, 50.0);
        lenient().when(commands.command(eq(SYSID), eq(MavEnums.MAV_CMD_DO_REPOSITION),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(),
                anyFloat())).thenReturn(MavEnums.MAV_RESULT_DENIED);

        dispatcher.execute(request.getId());

        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.getExecutionError()).contains("DO_REPOSITION rejected");
    }

    @Test
    @DisplayName("边界：非分发动作（ARM_START_MISSION）永不认领（不抢调度周期消费）")
    void neverClaimsSchedulerConsumedActions() {
        ApprovalRequest arm = approvals.submit(SYSID, "ARM_START_MISSION",
                "unattended-schedule", Map.of("dockId", 1L), TENANT);
        approvals.approve(arm.getId(), "alice", "", "", TENANT);

        dispatcher.execute(arm.getId());

        verify(commands, never()).ensureGuided(anyInt());
        assertThat(arm.isExecuted()).isFalse();
        assertThat(arm.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
    }

    @Test
    @DisplayName("事件通道：批准事件入队后异步执行（HTTP 线程不执行命令）")
    void eventEnqueuesAndExecutesAsynchronously() throws InterruptedException {
        ApprovalRequest request = approvedRequest(45.0, -73.0, 50.0);

        dispatcher.onApprovalApproved(new ApprovalApprovedEvent(request.getId(),
                "OBSTACLE_REPOSITION"));
        awaitSettled(request);

        assertThat(request.isExecuted()).isTrue();
        verify(commands).command(eq(SYSID), eq(MavEnums.MAV_CMD_DO_REPOSITION),
                eq(0f), eq(0f), eq(0f), eq(0f), eq(45.0f), eq(-73.0f), eq(50.0f));
    }

    @Test
    @DisplayName("扫描兜底：重启/丢事件后已批准分发动作仍会执行")
    void scanDispatchesApprovedRequests() throws InterruptedException {
        ApprovalRequest request = approvedRequest(45.0, -73.0, 50.0);

        dispatcher.dispatchApproved();
        awaitSettled(request);

        assertThat(request.isExecuted()).isTrue();
        verify(commands).ensureGuided(SYSID);
    }

    @Test
    @DisplayName("事件通道：非分发动作的批准事件被忽略")
    void ignoresApprovedEventForSchedulerConsumedAction() throws InterruptedException {
        ApprovalRequest arm = approvals.submit(SYSID, "ARM_START_MISSION",
                "unattended-schedule", Map.of("dockId", 1L), TENANT);
        approvals.approve(arm.getId(), "alice", "", "", TENANT);

        dispatcher.onApprovalApproved(new ApprovalApprovedEvent(arm.getId(),
                "ARM_START_MISSION"));
        Thread.sleep(150); // 给异步线程一个执行窗口（若被误入队）

        verify(commands, never()).ensureGuided(anyInt());
        assertThat(arm.isExecuted()).isFalse();
    }
}
