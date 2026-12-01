package io.aerofleet.cloud.dock;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.gate.AutoCommandGate;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.inspection.InspectionTaskService;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.cloud.mission.common.MissionUploadResult;
import io.aerofleet.mavlink.messages.MissionItemInt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UnattendedScheduler 审批流单测（2026-12-01，用户决策 1A；两次独立审查后的设计）。
 * <p>
 * 钉住：
 * <ul>
 *   <li>QUEUED/DENIED：审批门在**任何现场动作之前**——不开门、不上传、不 arm、
 *       不建巡检任务，run log 立即收口；</li>
 *   <li>跨租户（dock 租户 != 飞机归属）→ 拒绝且不碰现场；</li>
 *   <li>upload 失败/arm 被拒 → 中止（不继续 start），run FAILED；</li>
 *   <li>ALLOWED（消费批准）：完整生命周期执行并回写 recordAttempt(true)。</li>
 * </ul>
 */
@DisplayName("UnattendedScheduler — 审批门与现场安全")
class UnattendedSchedulerApprovalBlockedTest {

    private DockRunLogRepository runLogs;
    private DockRepository dockRepo;
    private DockService dockService;
    private DroneCommandService droneCmd;
    private InspectionTaskService inspectionTasks;
    private DeviceRegistry registry;
    private DockEntity dock;
    private DockScheduleEntity schedule;

    /** 桩门：固定返回给定判定，并记录 recordApprovalAttempt 调用。 */
    private static final class StubGate extends AutoCommandGate {
        private final Decision decision;
        final List<String> attempts = new ArrayList<>();

        StubGate(Decision decision) {
            super(true);
            this.decision = decision;
        }

        @Override
        public Decision decide(int sysid, String action, String source,
                               Map<String, Object> params, Integer tenantId) {
            return decision;
        }

        @Override
        public void recordApprovalAttempt(Long approvalId, boolean success, String detail) {
            attempts.add(approvalId + ":" + success);
        }
    }

    private static AutoCommandGate.Decision allowed(long approvalId) {
        return new AutoCommandGate.Decision(
                AutoCommandGate.Decision.Verdict.ALLOWED, approvalId, "approved");
    }

    @BeforeEach
    void setUp() {
        runLogs = mock(DockRunLogRepository.class);
        dockRepo = mock(DockRepository.class);
        dockService = mock(DockService.class);
        droneCmd = mock(DroneCommandService.class);
        inspectionTasks = mock(InspectionTaskService.class);

        dock = new DockEntity();
        dock.id = 5L;
        dock.sn = "DOCK-5";
        dock.droneSysid = 9;
        dock.tenantId = "7";
        dock.state = DockState.IDLE;

        schedule = new DockScheduleEntity();
        schedule.id = 7L;
        schedule.dockId = 5L;
        schedule.enabled = true;
        schedule.waypoints = "[[39.9,116.4,60]]";
    }

    private UnattendedScheduler newScheduler(AutoCommandGate gate) {
        registry = mock(DeviceRegistry.class);
        when(registry.tenantOf(9)).thenReturn(7);
        return new UnattendedScheduler(
                mock(DockScheduleRepository.class), runLogs,
                dockRepo, dockService,
                droneCmd, registry,
                new DockProperties(), new ObjectMapper(), inspectionTasks, gate);
    }

    private DockRunLogEntity lastRun() {
        ArgumentCaptor<DockRunLogEntity> captor = ArgumentCaptor.forClass(DockRunLogEntity.class);
        verify(runLogs, org.mockito.Mockito.atLeast(1)).save(captor.capture());
        List<DockRunLogEntity> all = captor.getAllValues();
        return all.get(all.size() - 1);
    }

    @Test
    @DisplayName("QUEUED：不碰机巢/不上传/不 arm，run log 收口并记录 approvalId")
    void queuedDoesNotTouchSite() {
        UnattendedScheduler scheduler = newScheduler(new StubGate(new AutoCommandGate.Decision(
                AutoCommandGate.Decision.Verdict.QUEUED, 42L, "pending human approval")));

        scheduler.execute(schedule, dock);

        verify(dockService, never()).sendCommand(any(Long.class), any());
        verify(droneCmd, never()).uploadMission(anyInt(), anyList());
        verify(droneCmd, never()).arm(anyInt());
        verify(droneCmd, never()).startMission(anyInt());
        verify(inspectionTasks, never()).createTask(any(), anyInt(), any(Double.class),
                any(Double.class), any());

        DockRunLogEntity saved = lastRun();
        assertThat(saved.result).isEqualTo("BLOCKED_PENDING_APPROVAL");
        assertThat(saved.finishedAt).isNotNull();
        assertThat(saved.reason).contains("approvalId=42");
        assertThat(schedule.lastResult).isEqualTo("BLOCKED_PENDING_APPROVAL");
    }

    @Test
    @DisplayName("DENIED：同样不碰现场，run.result=BLOCKED_BY_APPROVAL_GATE")
    void deniedDoesNotTouchSite() {
        UnattendedScheduler scheduler = newScheduler(new StubGate(new AutoCommandGate.Decision(
                AutoCommandGate.Decision.Verdict.DENIED, null, "action is not approval-managed")));

        scheduler.execute(schedule, dock);

        verify(dockService, never()).sendCommand(any(Long.class), any());
        verify(droneCmd, never()).arm(anyInt());
        DockRunLogEntity last = lastRun();
        assertThat(last.result).isEqualTo("BLOCKED_BY_APPROVAL_GATE");
        assertThat(last.finishedAt).isNotNull();
    }

    @Test
    @DisplayName("跨租户：dock.tenant=7 / 飞机归属=8 → 拒绝且不碰现场")
    void tenantMismatchRefused() {
        UnattendedScheduler scheduler = newScheduler(new StubGate(allowed(42L)));
        when(registry.tenantOf(9)).thenReturn(8);

        scheduler.execute(schedule, dock);

        verify(dockService, never()).sendCommand(any(Long.class), any());
        verify(droneCmd, never()).uploadMission(anyInt(), anyList());
        DockRunLogEntity last = lastRun();
        assertThat(last.result).isEqualTo("FAILED");
        assertThat(last.reason).contains("TENANT_MISMATCH");
    }

    @Test
    @DisplayName("upload 失败：中止（不 arm/start），关门并记 FAILED")
    void uploadFailureAbortsBeforeArm() {
        dock.state = DockState.OPEN;
        when(dockRepo.findById(5L)).thenReturn(Optional.of(dock));
        when(droneCmd.toMissionItems(anyList(), anyInt()))
                .thenReturn(Collections.<MissionItemInt>emptyList());
        when(droneCmd.uploadMission(anyInt(), anyList()))
                .thenReturn(MissionUploadResult.failure("mission rejected by geofence"));

        UnattendedScheduler scheduler = newScheduler(new StubGate(allowed(42L)));
        scheduler.execute(schedule, dock);

        verify(droneCmd, never()).arm(anyInt());
        verify(droneCmd, never()).startMission(anyInt());
        verify(dockService).sendCommand(eq(5L), eq(DockCommand.CLOSE_DOOR));
        DockRunLogEntity last = lastRun();
        assertThat(last.result).isEqualTo("FAILED");
        assertThat(last.reason).contains("mission upload failed");
    }

    @Test
    @DisplayName("arm 被拒（围栏 DENY 非零返回）：不继续 start，记 FAILED")
    void armRejectedAbortsBeforeStart() {
        dock.state = DockState.OPEN;
        when(dockRepo.findById(5L)).thenReturn(Optional.of(dock));
        when(droneCmd.toMissionItems(anyList(), anyInt()))
                .thenReturn(Collections.<MissionItemInt>emptyList());
        when(droneCmd.uploadMission(anyInt(), anyList()))
                .thenReturn(MissionUploadResult.ok(1));
        when(droneCmd.arm(9)).thenReturn(4);

        UnattendedScheduler scheduler = newScheduler(new StubGate(allowed(42L)));
        scheduler.execute(schedule, dock);

        verify(droneCmd, never()).startMission(anyInt());
        DockRunLogEntity last = lastRun();
        assertThat(last.result).isEqualTo("FAILED");
        assertThat(last.reason).contains("MAV_RESULT=4");
    }

    @Test
    @DisplayName("start 被拒：回滚 disarm，记 FAILED（不留解锁飞机）")
    void startRejectedDisarms() {
        dock.state = DockState.OPEN;
        when(dockRepo.findById(5L)).thenReturn(Optional.of(dock));
        when(droneCmd.toMissionItems(anyList(), anyInt()))
                .thenReturn(Collections.<MissionItemInt>emptyList());
        when(droneCmd.uploadMission(anyInt(), anyList()))
                .thenReturn(MissionUploadResult.ok(1));
        when(droneCmd.arm(9)).thenReturn(0);
        when(droneCmd.startMission(9)).thenReturn(4);

        UnattendedScheduler scheduler = newScheduler(new StubGate(allowed(42L)));
        scheduler.execute(schedule, dock);

        verify(droneCmd).disarm(9);
        DockRunLogEntity last = lastRun();
        assertThat(last.result).isEqualTo("FAILED");
        assertThat(last.reason).contains("startMission rejected");
    }

    @Test
    @DisplayName("ALLOWED：完整生命周期执行并回写 recordAttempt(true)")
    void allowedConsumesApprovalAndRecordsSuccess() {
        dock.state = DockState.OPEN;
        StubGate gate = new StubGate(allowed(42L));
        UnattendedScheduler scheduler = newScheduler(gate);

        when(dockRepo.findById(5L)).thenReturn(Optional.of(dock));
        when(droneCmd.toMissionItems(anyList(), anyInt()))
                .thenReturn(Collections.<MissionItemInt>emptyList());
        when(droneCmd.uploadMission(anyInt(), anyList()))
                .thenReturn(MissionUploadResult.ok(1));
        when(droneCmd.arm(9)).thenReturn(0);
        when(droneCmd.startMission(9)).thenReturn(0);
        DroneSnapshot pre = new DroneSnapshot(9);
        pre.armed = false;
        DroneSnapshot airborne = new DroneSnapshot(9);
        airborne.armed = true;
        airborne.relativeAlt = 10.0;
        DroneSnapshot landed = new DroneSnapshot(9);
        landed.armed = false;
        // 第 1 次=执行前 armed 检查，第 2 次=监测到起飞，第 3 次=已落地（任务完成）
        when(registry.get(9)).thenReturn(pre, airborne, landed);

        scheduler.execute(schedule, dock);

        assertThat(gate.attempts).containsExactly("42:true");
        assertThat(lastRun().result).isEqualTo("OK");
    }
}
