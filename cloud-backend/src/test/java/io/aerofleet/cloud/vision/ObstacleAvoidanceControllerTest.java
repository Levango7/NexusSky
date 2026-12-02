package io.aerofleet.cloud.vision;

import io.aerofleet.cloud.gate.ApprovalRequest;
import io.aerofleet.cloud.gate.ApprovalService;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.mavlink.enums.AvoidanceMode;
import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.enums.ThreatLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.lenient;

/**
 * ObstacleAvoidanceController 单测（M3 感知成像增强，FR-15/16/17/18/29）。
 * <p>
 * 覆盖：
 * <ul>
 *   <li>FR-15 避障配置（有效存储 + 数据约束校验）</li>
 *   <li>FR-16 威胁→命令映射（CRITICAL→紧急悬停 / HIGH→航点偏移 / HIGH→速度限制 / MEDIUM→不下发）</li>
 *   <li>FR-17 威胁降级解除（HIGH→MEDIUM 恢复速度）</li>
 *   <li>FR-18 状态查询</li>
 *   <li>FR-29 紧急悬停手动解除</li>
 *   <li>未启用避障不下发命令</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class ObstacleAvoidanceControllerTest {

    @Mock
    private DroneCommandService commands;
    @Mock
    private DeviceRegistry registry;

    private ObstacleAvoidanceController controller;

    @BeforeEach
    void setUp() {
        controller = new ObstacleAvoidanceController(commands, registry,
                new io.aerofleet.cloud.gate.AutoCommandGate(false));
        // command() 默认返回 0（MAV_RESULT_ACCEPTED）；lenient 因部分测试不触发 command()
        lenient().when(commands.command(anyInt(), anyInt(), anyFloat(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat())).thenReturn(0);
        // 重定位路径所需的遥测与模式前提（PR3b-1）：armed + 有效 heading/lat/lon/alt + GUIDED 可达
        lenient().when(registry.get(anyInt())).thenReturn(telemetrySnapshot());
        lenient().when(commands.ensureGuided(anyInt())).thenReturn(true);
    }

    private static DroneSnapshot telemetrySnapshot() {
        DroneSnapshot snap = new DroneSnapshot(1);
        snap.online = true;
        snap.armed = true;
        snap.heading = 90.0;
        snap.lat = 45.0;
        snap.lon = -73.0;
        snap.relativeAlt = 50.0;
        return snap;
    }

    // ===== FR-15 避障配置 =====

    @Test
    void configureValidConfigStoredAndReturned() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        ObstacleConfig result = controller.configure(cfg);
        assertSame(cfg, result, "configure should return the same config");
        assertSame(cfg, controller.getConfig(1), "config should be stored");
    }

    @Test
    void configureInvalidSafetyDistanceThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> new ObstacleConfig(1, 0.5, 0.2, AvoidanceMode.DISABLED, true, 5.0),
                "safetyDistanceM < 1.0 should reject");
    }

    @Test
    void configureEmergencyHoverNotLessThanSafetyThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> new ObstacleConfig(1, 5.0, 5.0, AvoidanceMode.DISABLED, true, 5.0),
                "emergencyHoverM >= safetyDistanceM should reject");
        assertThrows(IllegalArgumentException.class,
                () -> new ObstacleConfig(1, 5.0, 6.0, AvoidanceMode.DISABLED, true, 5.0),
                "emergencyHoverM > safetyDistanceM should reject");
    }

    @Test
    void configureNegativeMaxSpeedThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> new ObstacleConfig(1, 5.0, 2.0, AvoidanceMode.SPEED_LIMIT, true, -1.0),
                "maxSpeedMs < 0 should reject");
    }

    // ===== FR-16 威胁→命令映射 =====

    @Test
    void criticalThreatSendsEmergencyHoverCommand() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 1.5, 0, ThreatLevel.CRITICAL);

        ArgumentCaptor<Integer> cmdCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(commands).command(eq(1), cmdCaptor.capture(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
        assertEquals(MavEnums.MAV_CMD_DO_SET_MODE, cmdCaptor.getValue(),
                "CRITICAL should send DO_SET_MODE");

        ObstacleStatus status = controller.getStatus(1);
        assertTrue(status.inEmergencyHover, "should be in emergency hover");
    }

    @Test
    void highThreatWaypointOffsetSendsRepositionCommand() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 4.0, 90, ThreatLevel.HIGH);

        ArgumentCaptor<Integer> cmdCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Float> p4 = ArgumentCaptor.forClass(Float.class);
        ArgumentCaptor<Float> p5 = ArgumentCaptor.forClass(Float.class);
        ArgumentCaptor<Float> p6 = ArgumentCaptor.forClass(Float.class);
        ArgumentCaptor<Float> p7 = ArgumentCaptor.forClass(Float.class);
        verify(commands).command(eq(1), cmdCaptor.capture(), anyFloat(), anyFloat(),
                anyFloat(), p4.capture(), p5.capture(), p6.capture(), p7.capture());
        assertEquals(MavEnums.MAV_CMD_DO_REPOSITION, cmdCaptor.getValue(),
                "HIGH + WAYPOINT_OFFSET should send DO_REPOSITION");
        // heading=90，障碍方向=90（机头相对）→ 障碍在正南，反方向=正北：
        // 目标纬度 = 45 + 5m/R，经度不变，高度取相对高 50m
        assertEquals(0.0f, p4.getValue(), 0.0001f, "p4 must not encode direction");
        assertEquals(45.0 + 5.0 / 111194.93, p5.getValue(), 1e-4, "target lat moves north by 5m");
        assertEquals(-73.0f, p6.getValue(), 1e-4, "target lon unchanged");
        assertEquals(50.0f, p7.getValue(), 0.001f, "alt = current relative alt");
    }

    @Test
    void fenceDeniedRepositionDoesNotMarkAvoidanceMode() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);
        when(commands.command(anyInt(), eq(MavEnums.MAV_CMD_DO_REPOSITION),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(),
                anyFloat())).thenReturn(MavEnums.MAV_RESULT_DENIED);
        AvoidanceMode before = controller.getStatus(1).lastMode;

        controller.onObstacleReport(1, 4.0, 90, ThreatLevel.HIGH);

        assertEquals(before, controller.getStatus(1).lastMode,
                "围栏 DENY 不得把状态显示成避让中");
    }

    @Test
    void ensureGuidedFailureBlocksReposition() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);
        when(commands.ensureGuided(1)).thenReturn(false);
        AvoidanceMode before = controller.getStatus(1).lastMode;

        controller.onObstacleReport(1, 4.0, 90, ThreatLevel.HIGH);

        verify(commands, never()).command(anyInt(), eq(MavEnums.MAV_CMD_DO_REPOSITION),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(),
                anyFloat());
        assertEquals(before, controller.getStatus(1).lastMode,
                "GUIDED 切换失败不得改变避让模式显示");
    }

    @Test
    void waypointOffsetBlockedByApprovalGate() {
        // 审批门开启（默认）：位置变更（DO_REPOSITION）不得自动下发。
        ObstacleAvoidanceController gated = new ObstacleAvoidanceController(commands, registry,
                new io.aerofleet.cloud.gate.AutoCommandGate(true));
        gated.configure(new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0));

        gated.onObstacleReport(1, 4.0, 90, ThreatLevel.HIGH);

        verify(commands, never()).command(anyInt(), anyInt(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
    }

    @Test
    void waypointOffsetQueuesApprovalWithTargetCoords() {
        // 审批开启（PR3b-2）：自动避障只入队，申请单里带审批人看到的完整目标坐标。
        ApprovalService approvals = new ApprovalService(300, 100, 3600, 604800);
        ObstacleAvoidanceController gated = new ObstacleAvoidanceController(commands, registry,
                new io.aerofleet.cloud.gate.AutoCommandGate(true, approvals));
        gated.configure(new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0));

        gated.onObstacleReport(1, 4.0, 90, ThreatLevel.HIGH);

        verify(commands, never()).command(anyInt(), anyInt(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
        verify(commands, never()).ensureGuided(anyInt());
        java.util.List<ApprovalRequest> pending =
                approvals.list(ApprovalRequest.Status.PENDING, null);
        assertEquals(1, pending.size(), "应生成一张待批申请单");
        ApprovalRequest request = pending.get(0);
        assertEquals("OBSTACLE_REPOSITION", request.getAction());
        assertEquals(1, request.getSysid());
        // 与 PR3b-1 的几何一致：heading=90、障碍方向=90 → 目标北移 5m
        assertEquals(45.0 + 5.0 / 111194.93,
                (Double) request.getParams().get("lat"), 1e-4, "target lat moves north by 5m");
        assertEquals(-73.0, (Double) request.getParams().get("lon"), 1e-6, "target lon unchanged");
        assertEquals(50.0, (Double) request.getParams().get("alt"), 1e-6, "alt = relative alt");
        assertNotEquals(AvoidanceMode.WAYPOINT_OFFSET, gated.getStatus(1).lastMode,
                "待审批期间不得显示避让中");
    }

    @Test
    void approvedRepositionIsNotExecutedByObstacleReportLoop() {
        // 批准后的执行属于 ApprovedCommandDispatcher：报告循环只入队/复用，绝不下发命令。
        ApprovalService approvals = new ApprovalService(300, 100, 3600, 604800);
        ObstacleAvoidanceController gated = new ObstacleAvoidanceController(commands, registry,
                new io.aerofleet.cloud.gate.AutoCommandGate(true, approvals));
        gated.configure(new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0));

        gated.onObstacleReport(1, 4.0, 90, ThreatLevel.HIGH);
        ApprovalRequest request = approvals.list(ApprovalRequest.Status.PENDING, null).get(0);
        approvals.approve(request.getId(), "alice", "ok", "", null);

        gated.onObstacleReport(1, 4.0, 90, ThreatLevel.HIGH);

        verify(commands, never()).command(anyInt(), anyInt(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
        assertEquals(1, approvals.size(), "已批准单应被复用而不是重复申请");
        assertEquals(AvoidanceMode.DISABLED, gated.getStatus(1).lastMode,
                "报告循环不得把已批准单直接执行");
    }

    @Test
    void emergencyHoverBypassesApprovalGate() {
        // 安全动作（紧急悬停）不经审批门：减少风险的动作必须始终可用。
        ObstacleAvoidanceController gated = new ObstacleAvoidanceController(commands, registry,
                new io.aerofleet.cloud.gate.AutoCommandGate(true));
        gated.configure(new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0));

        gated.onObstacleReport(1, 1.0, 90, ThreatLevel.CRITICAL);

        verify(commands).command(eq(1), eq(MavEnums.MAV_CMD_DO_SET_MODE), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
    }

    @Test
    void highThreatSpeedLimitSendsChangeSpeedCommand() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.SPEED_LIMIT, true, 5.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 4.0, 0, ThreatLevel.HIGH);

        ArgumentCaptor<Integer> cmdCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Float> p2Captor = ArgumentCaptor.forClass(Float.class);
        verify(commands).command(eq(1), cmdCaptor.capture(), anyFloat(), p2Captor.capture(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
        assertEquals(MavEnums.MAV_CMD_DO_CHANGE_SPEED, cmdCaptor.getValue(),
                "HIGH + SPEED_LIMIT should send DO_CHANGE_SPEED");
        assertEquals(5.0f, p2Captor.getValue(), 0.001f,
                "speed should be limited to maxSpeedMs");
    }

    @Test
    void highThreatEmergencyHoverModeSendsSetModeCommand() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.EMERGENCY_HOVER, true, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 4.0, 0, ThreatLevel.HIGH);

        ArgumentCaptor<Integer> cmdCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(commands).command(eq(1), cmdCaptor.capture(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
        assertEquals(MavEnums.MAV_CMD_DO_SET_MODE, cmdCaptor.getValue(),
                "HIGH + EMERGENCY_HOVER should send DO_SET_MODE");
    }

    @Test
    void mediumThreatSendsNoCommand() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 8.0, 0, ThreatLevel.MEDIUM);

        verifyNoInteractions(commands);
    }

    @Test
    void lowThreatSendsNoCommand() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 15.0, 0, ThreatLevel.LOW);

        verifyNoInteractions(commands);
    }

    @Test
    void notEnabledSendsNoCommand() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, false, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 1.5, 0, ThreatLevel.CRITICAL);

        verifyNoInteractions(commands);
    }

    @Test
    void noConfigSendsNoCommand() {
        // 未配置避障的飞机
        controller.onObstacleReport(99, 1.5, 0, ThreatLevel.CRITICAL);
        verifyNoInteractions(commands);
    }

    @Test
    void disabledModeSendsNoCommand() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.DISABLED, true, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 4.0, 0, ThreatLevel.HIGH);

        verifyNoInteractions(commands);
    }

    // ===== FR-17 威胁降级解除 =====

    @Test
    void threatDegradedFromHighToMediumRestoresSpeed() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.SPEED_LIMIT, true, 5.0);
        controller.configure(cfg);

        // HIGH → 限速
        controller.onObstacleReport(1, 4.0, 0, ThreatLevel.HIGH);
        // MEDIUM → 解除（恢复速度）
        controller.onObstacleReport(1, 8.0, 0, ThreatLevel.MEDIUM);

        // 应下发 2 次命令：限速 + 恢复
        verify(commands, times(2)).command(eq(1), anyInt(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());

        // 第 2 次应为恢复速度：DO_CHANGE_SPEED p2=-1
        ArgumentCaptor<Integer> cmdCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Float> p2Captor = ArgumentCaptor.forClass(Float.class);
        verify(commands, times(2)).command(eq(1), cmdCaptor.capture(), anyFloat(),
                p2Captor.capture(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
        // captor 按调用顺序捕获所有值
        assertEquals(MavEnums.MAV_CMD_DO_CHANGE_SPEED, cmdCaptor.getAllValues().get(0));
        assertEquals(MavEnums.MAV_CMD_DO_CHANGE_SPEED, cmdCaptor.getAllValues().get(1));
        // 第 2 次的 p2 应为 -1（恢复默认速度）
        assertEquals(-1.0f, p2Captor.getAllValues().get(1), 0.001f,
                "threat degraded should restore speed (p2=-1)");
    }

    @Test
    void criticalNotAutoReleasedOnThreatDegrade() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.EMERGENCY_HOVER, true, 10.0);
        controller.configure(cfg);

        // CRITICAL → 紧急悬停
        controller.onObstacleReport(1, 1.0, 0, ThreatLevel.CRITICAL);
        assertTrue(controller.getStatus(1).inEmergencyHover);

        // MEDIUM → CRITICAL 不自动解除（FR-17）
        controller.onObstacleReport(1, 8.0, 0, ThreatLevel.MEDIUM);
        assertTrue(controller.getStatus(1).inEmergencyHover,
                "CRITICAL emergency hover should not auto-release on threat degrade");
    }

    // ===== FR-18 状态查询 =====

    @Test
    void getStatusReturnsInitializedStatus() {
        ObstacleStatus status = controller.getStatus(1);
        assertNotNull(status);
        assertEquals(ThreatLevel.NONE, status.currentThreat);
        assertEquals(Double.MAX_VALUE, status.nearestDistance, 0.001);
        assertFalse(status.inEmergencyHover);
    }

    @Test
    void getStatusReflectsLatestReport() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 4.0, 45, ThreatLevel.HIGH);

        ObstacleStatus status = controller.getStatus(1);
        assertEquals(ThreatLevel.HIGH, status.currentThreat);
        assertEquals(4.0, status.nearestDistance, 0.001);
        assertEquals(45.0, status.nearestDirectionDeg, 0.001);
        assertTrue(status.lastReportTime > 0);
    }

    // ===== FR-25 配置查询 =====

    @Test
    void getConfigReturnsNullForUnknownSysid() {
        assertNull(controller.getConfig(999));
    }

    // ===== FR-29 紧急悬停手动解除 =====

    @Test
    void releaseClearsEmergencyHover() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);

        controller.onObstacleReport(1, 1.0, 0, ThreatLevel.CRITICAL);
        assertTrue(controller.getStatus(1).inEmergencyHover);

        controller.release(1);
        assertFalse(controller.getStatus(1).inEmergencyHover,
                "release should clear emergency hover flag");
    }

    @Test
    void releaseNoOpIfNotInEmergencyHover() {
        controller.release(1); // 未曾进入紧急悬停，不应抛异常
        // 无异常即通过
    }

    // ===== 并发安全（DFX 4.2）=====

    @Test
    void commandFailureDoesNotPropagate() {
        ObstacleConfig cfg = new ObstacleConfig(1, 5.0, 2.0,
                AvoidanceMode.WAYPOINT_OFFSET, true, 10.0);
        controller.configure(cfg);

        // 模拟命令下发失败
        when(commands.command(anyInt(), eq(MavEnums.MAV_CMD_DO_SET_MODE), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat()))
                .thenThrow(new RuntimeException("send failed"));

        // CRITICAL 时命令失败，不应抛异常（per-sysid try-catch 隔离）
        assertDoesNotThrow(() ->
                controller.onObstacleReport(1, 1.0, 0, ThreatLevel.CRITICAL));
    }
}