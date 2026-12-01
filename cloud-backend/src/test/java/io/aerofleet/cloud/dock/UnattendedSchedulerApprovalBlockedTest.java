package io.aerofleet.cloud.dock;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.gate.AutoCommandGate;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.inspection.InspectionTaskService;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * UnattendedScheduler 审批阻塞分支单测（2026-12-01，用户决策 1A）。
 * <p>
 * 两次独立审查后的设计：审批门在**任何现场动作之前**。QUEUED/DENIED 时：
 * 不开门、不上传任务、不 arm、不建巡检任务；run log 立即收口（finishedAt 非空），
 * 机巢保持原状（无半执行现场）。
 */
@DisplayName("UnattendedScheduler — 审批阻塞分支（不碰现场）")
class UnattendedSchedulerApprovalBlockedTest {

    private DockRunLogRepository runLogs;
    private DockService dockService;
    private DroneCommandService droneCmd;
    private InspectionTaskService inspectionTasks;
    private UnattendedScheduler scheduler;
    private DockEntity dock;
    private DockScheduleEntity schedule;

    /** 桩门：按需返回 QUEUED/DENIED，不依赖 ApprovalService。 */
    private static final class StubGate extends AutoCommandGate {
        private final Decision decision;

        StubGate(Decision decision) {
            super(true);
            this.decision = decision;
        }

        @Override
        public Decision decide(int sysid, String action, String source,
                               Map<String, Object> params, Integer tenantId) {
            return decision;
        }
    }

    @BeforeEach
    void setUp() {
        runLogs = mock(DockRunLogRepository.class);
        dockService = mock(DockService.class);
        droneCmd = mock(DroneCommandService.class);
        inspectionTasks = mock(InspectionTaskService.class);
        scheduler = newScheduler(new StubGate(new AutoCommandGate.Decision(
                AutoCommandGate.Decision.Verdict.QUEUED, 42L, "pending human approval")));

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
    }

    private UnattendedScheduler newScheduler(AutoCommandGate gate) {
        return new UnattendedScheduler(
                mock(DockScheduleRepository.class), runLogs,
                mock(DockRepository.class), dockService,
                droneCmd, mock(DeviceRegistry.class),
                new DockProperties(), new ObjectMapper(), inspectionTasks, gate);
    }

    @Test
    @DisplayName("QUEUED：不碰机巢/不上传/不 arm，run log 收口并记录 approvalId")
    void queuedDoesNotTouchSite() {
        scheduler.execute(schedule, dock);

        // 无任何现场动作
        verify(dockService, never()).sendCommand(any(Long.class), any());
        verify(droneCmd, never()).uploadMission(anyInt(), anyList());
        verify(droneCmd, never()).arm(anyInt());
        verify(droneCmd, never()).startMission(anyInt());
        verify(inspectionTasks, never()).createTask(any(), anyInt(), any(Double.class),
                any(Double.class), any());

        // run log 立即收口：先落 RUNNING、阻塞分支再落 BLOCKED_PENDING_APPROVAL
        ArgumentCaptor<DockRunLogEntity> runCaptor = ArgumentCaptor.forClass(DockRunLogEntity.class);
        verify(runLogs, org.mockito.Mockito.atLeast(1)).save(runCaptor.capture());
        DockRunLogEntity saved = runCaptor.getAllValues().get(runCaptor.getAllValues().size() - 1);
        assertThat(saved.result).isEqualTo("BLOCKED_PENDING_APPROVAL");
        assertThat(saved.finishedAt).isNotNull();
        assertThat(saved.reason).contains("approvalId=42");
        assertThat(schedule.lastResult).isEqualTo("BLOCKED_PENDING_APPROVAL");
    }

    @Test
    @DisplayName("DENIED：同样不碰现场，run.result=BLOCKED_BY_APPROVAL_GATE")
    void deniedDoesNotTouchSite() {
        UnattendedScheduler denied = newScheduler(new StubGate(new AutoCommandGate.Decision(
                AutoCommandGate.Decision.Verdict.DENIED, null, "action is not approval-managed")));

        denied.execute(schedule, dock);

        verify(dockService, never()).sendCommand(any(Long.class), any());
        verify(droneCmd, never()).arm(anyInt());
        ArgumentCaptor<DockRunLogEntity> runCaptor = ArgumentCaptor.forClass(DockRunLogEntity.class);
        verify(runLogs, org.mockito.Mockito.atLeast(1)).save(runCaptor.capture());
        DockRunLogEntity last = runCaptor.getAllValues().get(runCaptor.getAllValues().size() - 1);
        assertThat(last.result).isEqualTo("BLOCKED_BY_APPROVAL_GATE");
        assertThat(last.finishedAt).isNotNull();
    }
}
