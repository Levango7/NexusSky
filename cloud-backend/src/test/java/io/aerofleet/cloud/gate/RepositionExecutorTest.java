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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * RepositionExecutor 单测（PR3b-3；PR3b-2 的复核用例从 dispatcher 迁入）。
 * <p>
 * 钉住「执行前 fail-closed 复核」：租户归属/在线/armed/目标有限性/GUIDED 可达/
 * DO_REPOSITION 必须 ACCEPTED；失败返回原因字符串（调用方回写 FAILED）。
 */
@ExtendWith(MockitoExtension.class)
class RepositionExecutorTest {

    private static final int SYSID = 9;
    private static final int TENANT = 7;

    @Mock
    private DeviceRegistry registry;
    @Mock
    private DroneCommandService commands;

    private RepositionExecutor executor;
    private DroneSnapshot snapshot;

    @BeforeEach
    void setUp() {
        executor = new RepositionExecutor(registry, commands);
        snapshot = new DroneSnapshot(SYSID);
        snapshot.online = true;
        snapshot.armed = true;
        lenient().when(registry.get(SYSID)).thenReturn(snapshot);
        lenient().when(registry.tenantOf(SYSID)).thenReturn(TENANT);
        lenient().when(commands.ensureGuided(SYSID)).thenReturn(true);
        lenient().when(commands.command(anyInt(), anyInt(), anyFloat(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat())).thenReturn(0);
    }

    @Test
    @DisplayName("成功：先 ensureGuided，再按目标坐标下发 DO_REPOSITION")
    void performsReposition() {
        String failure = executor.perform(SYSID, 45.0, -73.0, 50.0, TENANT);

        assertThat(failure).isNull();
        verify(commands).ensureGuided(SYSID);
        verify(commands).command(eq(SYSID), eq(MavEnums.MAV_CMD_DO_REPOSITION),
                eq(0f), eq(0f), eq(0f), eq(0f), eq(45.0f), eq(-73.0f), eq(50.0f));
    }

    @Test
    @DisplayName("复核：设备租户与期望租户不一致 → TENANT_MISMATCH，不下发")
    void rejectsTenantMismatch() {
        whenTenant(8);

        String failure = executor.perform(SYSID, 45.0, -73.0, 50.0, TENANT);

        assertThat(failure).contains("TENANT_MISMATCH");
        verify(commands, never()).ensureGuided(anyInt());
    }

    @Test
    @DisplayName("复核：飞机离线 → DRONE_OFFLINE，不下发")
    void rejectsOfflineDrone() {
        snapshot.online = false;

        String failure = executor.perform(SYSID, 45.0, -73.0, 50.0, TENANT);

        assertThat(failure).contains("DRONE_OFFLINE");
        verify(commands, never()).ensureGuided(anyInt());
    }

    @Test
    @DisplayName("复核：未 armed（已落地）→ NOT_ARMED，不下发")
    void rejectsUnarmedDrone() {
        snapshot.armed = false;

        String failure = executor.perform(SYSID, 45.0, -73.0, 50.0, TENANT);

        assertThat(failure).contains("NOT_ARMED");
        verify(commands, never()).ensureGuided(anyInt());
    }

    @Test
    @DisplayName("复核：目标坐标非法（NaN/超范围/alt≤0）→ INVALID_TARGET，不下发")
    void rejectsInvalidTarget() {
        String failure = executor.perform(SYSID, Double.NaN, -73.0, 50.0, TENANT);

        assertThat(failure).contains("INVALID_TARGET");
        verify(commands, never()).ensureGuided(anyInt());
    }

    @Test
    @DisplayName("复核：GUIDED 切换失败 → GUIDED_SWITCH_FAILED，不发送 DO_REPOSITION")
    void rejectsWhenGuidedSwitchFails() {
        lenient().when(commands.ensureGuided(SYSID)).thenReturn(false);

        String failure = executor.perform(SYSID, 45.0, -73.0, 50.0, TENANT);

        assertThat(failure).contains("GUIDED_SWITCH_FAILED");
        verify(commands, never()).command(anyInt(), anyInt(), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat());
    }

    @Test
    @DisplayName("复核：DO_REPOSITION 被拒（围栏/固件）→ 返回 MAV_RESULT，不记成功")
    void rejectsWhenCommandDenied() {
        lenient().when(commands.command(eq(SYSID), eq(MavEnums.MAV_CMD_DO_REPOSITION),
                anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(), anyFloat(),
                anyFloat())).thenReturn(MavEnums.MAV_RESULT_DENIED);

        String failure = executor.perform(SYSID, 45.0, -73.0, 50.0, TENANT);

        assertThat(failure).contains("DO_REPOSITION rejected");
    }

    @Test
    @DisplayName("异常隔离：命令通道抛异常 → EXECUTION_ERROR（不向上抛）")
    void wrapsException() {
        lenient().when(commands.ensureGuided(SYSID)).thenThrow(new RuntimeException("link down"));

        String failure = executor.perform(SYSID, 45.0, -73.0, 50.0, TENANT);

        assertThat(failure).contains("EXECUTION_ERROR");
    }

    private void whenTenant(int tenant) {
        lenient().when(registry.tenantOf(SYSID)).thenReturn(tenant);
    }
}
