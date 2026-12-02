package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gate.AutoCommandGate;
import io.aerofleet.cloud.gate.RepositionExecutor;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CloudFleetCommandSink 单测（PR3b-3）。
 * <p>
 * 钉住编排引擎执行端口的控制面语义：
 * <ul>
 *   <li>仅空中机：离线/未解锁/在地面的成员拒绝（门与执行器均不被触碰）；</li>
 *   <li>逐机审批：门返回 QUEUED 视为「已受理」且不下发命令；</li>
 *   <li>逃生阀：门返回 ALLOWED 时才经执行器直接下发，失败返回 false；</li>
 *   <li>载荷配置仅记录：recordPayload 不触发任何门/命令通道。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class CloudFleetCommandSinkTest {

    private static final int SYSID = 9;
    private static final int TENANT = 7;

    @Mock
    private DeviceRegistry registry;
    @Mock
    private AutoCommandGate gate;
    @Mock
    private RepositionExecutor executor;

    private CloudFleetCommandSink sink;
    private DroneSnapshot snapshot;

    @BeforeEach
    void setUp() {
        sink = new CloudFleetCommandSink(registry, gate, executor);
        snapshot = new DroneSnapshot(SYSID);
        snapshot.online = true;
        snapshot.armed = true;
        snapshot.relativeAlt = 30.0;
        lenient().when(registry.get(SYSID)).thenReturn(snapshot);
        lenient().when(registry.tenantOf(SYSID)).thenReturn(TENANT);
    }

    private static AutoCommandGate.Decision decision(
            AutoCommandGate.Decision.Verdict verdict, Long approvalId) {
        return new AutoCommandGate.Decision(verdict, approvalId, "unit-test");
    }

    @Test
    @DisplayName("仅空中机：离线拒绝，门/执行器都不触碰")
    void rejectsOffline() {
        snapshot.online = false;

        boolean accepted = sink.reposition(SYSID, 22.59, 113.93, 120.0, "orch-plan:1");

        assertThat(accepted).isFalse();
        verifyNoInteractions(gate, executor);
    }

    @Test
    @DisplayName("仅空中机：未解锁/在地面（relativeAlt≤0）拒绝")
    void rejectsNotAirborne() {
        snapshot.relativeAlt = 0.0;

        assertThat(sink.reposition(SYSID, 22.59, 113.93, 120.0, "orch-plan:1")).isFalse();
        snapshot.relativeAlt = Double.NaN;
        assertThat(sink.reposition(SYSID, 22.59, 113.93, 120.0, "orch-plan:1")).isFalse();
        verifyNoInteractions(gate, executor);
    }

    @Test
    @DisplayName("逐机审批：门 QUEUED → 已受理，不下发命令")
    void queuesForApproval() {
        when(gate.decide(anyInt(), any(), any(), any(), any()))
                .thenReturn(decision(AutoCommandGate.Decision.Verdict.QUEUED, 42L));

        boolean accepted = sink.reposition(SYSID, 22.59, 113.93, 120.0, "orch-plan:1");

        assertThat(accepted).isTrue();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(gate).decide(eq(SYSID), eq("FLEET_REPOSITION"),
                eq("emergency-orchestrator"), params.capture(), eq(TENANT));
        assertThat(params.getValue()).containsEntry("lat", 22.59)
                .containsEntry("lon", 113.93)
                .containsEntry("alt", 120.0)
                .containsEntry("missionRef", "orch-plan:1");
        verify(executor, never()).perform(anyInt(), anyDouble(), anyDouble(),
                anyDouble(), any());
    }

    @Test
    @DisplayName("逃生阀：门 ALLOWED → 执行器直接下发，成功返回 true")
    void escapeHatchPerforms() {
        when(gate.decide(anyInt(), any(), any(), any(), any()))
                .thenReturn(decision(AutoCommandGate.Decision.Verdict.ALLOWED, null));
        lenient().when(executor.perform(SYSID, 22.59, 113.93, 120.0, TENANT)).thenReturn(null);

        boolean accepted = sink.reposition(SYSID, 22.59, 113.93, 120.0, "orch-plan:1");

        assertThat(accepted).isTrue();
        verify(executor).perform(SYSID, 22.59, 113.93, 120.0, TENANT);
    }

    @Test
    @DisplayName("逃生阀：执行器失败 → false（拒绝，不谎报受理）")
    void escapeHatchFailureRejected() {
        when(gate.decide(anyInt(), any(), any(), any(), any()))
                .thenReturn(decision(AutoCommandGate.Decision.Verdict.ALLOWED, null));
        lenient().when(executor.perform(SYSID, 22.59, 113.93, 120.0, TENANT))
                .thenReturn("GUIDED_SWITCH_FAILED");

        assertThat(sink.reposition(SYSID, 22.59, 113.93, 120.0, "orch-plan:1")).isFalse();
    }

    @Test
    @DisplayName("门 DENIED（动作未管理/队列满）→ false")
    void deniedRejected() {
        when(gate.decide(anyInt(), any(), any(), any(), any()))
                .thenReturn(decision(AutoCommandGate.Decision.Verdict.DENIED, null));

        assertThat(sink.reposition(SYSID, 22.59, 113.93, 120.0, "orch-plan:1")).isFalse();
        verifyNoInteractions(executor);
    }

    @Test
    @DisplayName("载荷配置仅记录：不触发门/命令通道")
    void payloadRecordOnly() {
        sink.recordPayload(SYSID, 1, 2, 23, "orch-plan:1");

        verifyNoInteractions(gate, executor);
    }
}
