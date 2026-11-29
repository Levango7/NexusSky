package io.aerofleet.cloud.mission.common;

import io.aerofleet.cloud.geofence.GeofenceInterceptService;
import io.aerofleet.cloud.geofence.InterceptVerdict;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.UdpGateway;
import io.aerofleet.cloud.telemetry.PendingAcks;
import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.MissionItemInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.doubleThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 命令围栏闸门（2026-11-30）：任务上传与位置命令的围栏预检。
 *
 * <p>此前 {@code uploadMission} 无任何坐标校验（航线可整体飞入禁飞区），
 * {@code isInterceptRequired} 只拦 ARM/TAKEOFF（raw 端点下发的 DO_REPOSITION
 * 可把飞机重定位到任意坐标）。本测试钉住两条新闸门：
 * <ul>
 *   <li>任务上传逐航点检查，任一点 DENY 即拒绝（不发起 MISSION_COUNT）；</li>
 *   <li>DO_REPOSITION 按目标坐标（p5/p6）检查，DENY 时返回 MAV_RESULT_DENIED。</li>
 * </ul>
 */
@DisplayName("命令围栏闸门：任务上传与位置命令")
class CommandGeofenceGateTest {

    private static final double RESTRICTED_LAT = 22.6;
    private static final double RESTRICTED_LON = 113.9;

    private DroneCommandService newService(UdpGateway gateway, GeofenceInterceptService intercept) {
        DeviceRegistry registry = new DeviceRegistry();
        registry.registerIfAbsent(1);
        DroneCommandService service =
                new DroneCommandService(gateway, new PendingAcks(), registry, 1);
        ReflectionTestUtils.setField(service, "geofenceIntercept", intercept);
        return service;
    }

    private static MissionItemInt waypoint(int seq, double lat, double lon) {
        return new MissionItemInt(1, 1, seq, MavEnums.MAV_FRAME_GLOBAL_RELATIVE_ALT_INT,
                MavEnums.MAV_CMD_NAV_WAYPOINT, 0, 1, 0, 0, 0, 0,
                (int) Math.round(lat * 1e7), (int) Math.round(lon * 1e7), 50.0f,
                MavEnums.MAV_MISSION_TYPE_MISSION);
    }

    @Test
    @DisplayName("任务上传：航点在禁飞区 → 拒绝（不发起 MISSION_COUNT）")
    void uploadMission_waypointInRestriction_denied() {
        GeofenceInterceptService intercept = mock(GeofenceInterceptService.class);
        when(intercept.check(anyInt(), anyString(), anyDouble(), anyDouble()))
                .thenReturn(InterceptVerdict.allow());
        when(intercept.check(eq(1), eq("MISSION_UPLOAD"),
                doubleThat(v -> Math.abs(v - RESTRICTED_LAT) < 1e-6),
                doubleThat(v -> Math.abs(v - RESTRICTED_LON) < 1e-6)))
                .thenReturn(InterceptVerdict.deny(
                        InterceptVerdict.DenyReason.IN_RESTRICTION_ZONE, null));
        DroneCommandService service = newService(null, intercept);

        MissionUploadResult result = service.uploadMission(1,
                List.of(waypoint(1, RESTRICTED_LAT, RESTRICTED_LON)));

        assertThat(result.status()).isEqualTo("error");
        assertThat(result.error()).contains("geofence");
    }

    @Test
    @DisplayName("任务上传：航点全部合法 → 通过闸门进入上传流（协议层超时，非围栏拒绝）")
    void uploadMission_safeWaypoints_passesGate() {
        GeofenceInterceptService intercept = mock(GeofenceInterceptService.class);
        when(intercept.check(anyInt(), anyString(), anyDouble(), anyDouble()))
                .thenReturn(InterceptVerdict.allow());
        DroneCommandService service = newService(mock(UdpGateway.class), intercept);

        MissionUploadResult result = service.uploadMission(1,
                List.of(waypoint(1, 22.5, 113.8)));

        // 无无人机应答 → 协议层 10s 超时；关键断言是「不是围栏拒绝」。
        assertThat(result.error()).isNotNull()
                .doesNotContain("geofence")
                .contains("timeout");
    }

    @Test
    @DisplayName("位置命令：DO_REPOSITION 按目标坐标预检 → DENY 时 MAV_RESULT_DENIED")
    void reposition_toRestriction_denied() {
        GeofenceInterceptService intercept = mock(GeofenceInterceptService.class);
        when(intercept.check(anyInt(), anyString(), anyDouble(), anyDouble()))
                .thenReturn(InterceptVerdict.deny(
                        InterceptVerdict.DenyReason.IN_RESTRICTION_ZONE, null));
        DroneCommandService service = newService(null, intercept);

        int result = service.command(1, MavEnums.MAV_CMD_DO_REPOSITION,
                0, 0, 0, 0, (float) RESTRICTED_LAT, (float) RESTRICTED_LON, 30.0f);

        assertThat(result).isEqualTo(MavEnums.MAV_RESULT_DENIED);
        // 关键：检查点必须是**目标坐标**（p5/p6），不是无人机当前位置
        // （registry 未填位置 = 0/0；用当前位置会放过「飞机在合法区、目标在禁飞区」）。
        ArgumentCaptor<Double> latCap = ArgumentCaptor.forClass(Double.class);
        ArgumentCaptor<Double> lonCap = ArgumentCaptor.forClass(Double.class);
        verify(intercept).check(eq(1), eq("DO_REPOSITION"), latCap.capture(), lonCap.capture());
        assertThat(latCap.getValue()).isCloseTo(RESTRICTED_LAT, within(1e-4));
        assertThat(lonCap.getValue()).isCloseTo(RESTRICTED_LON, within(1e-4));
    }
}
