package io.aerofleet.cloud.api.controller;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.cloud.vision.ObstacleAvoidanceController;
import io.aerofleet.cloud.vision.RadarController;
import io.aerofleet.cloud.vision.RotorController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 硬件/避障按 sysid 读取与操作的租户可见性守卫（安全审查 C1）。
 *
 * <p>与 {@code DroneController.require()} 同口径：不可见/不存在一律 404，
 * 不泄露别租户设备的存在性。
 */
@DisplayName("硬件/避障端点的租户可见性")
class HardwareVisibilityTest {

    private static final int TENANT = 42;
    private static final int OTHER_TENANT = 43;

    private DeviceRegistry registry;
    private RadarController radar;
    private RotorController rotor;
    private ObstacleAvoidanceController obstacleService;
    private HardwareDataController hardware;
    private ObstacleController obstacle;

    @BeforeEach
    void setUp() {
        registry = new DeviceRegistry();
        DroneSnapshot d = registry.registerIfAbsent(1);
        d.tenantId = TENANT;

        radar = mock(RadarController.class);
        rotor = mock(RotorController.class);
        obstacleService = mock(ObstacleAvoidanceController.class);
        hardware = new HardwareDataController(radar, rotor, registry);
        obstacle = new ObstacleController(obstacleService, registry);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("别租户读雷达/动力/LiDAR/IMU → 404 unknown or not visible")
    void otherTenantCannotReadHardware() {
        TenantContext.setTenantId(OTHER_TENANT);
        assertUnknown(hardware.getRadarConfig(1));
        assertUnknown(hardware.getRadarStatus(1));
        assertUnknown(hardware.getRadarTargets(1));
        assertUnknown(hardware.getRotorTelemetry(1));
        assertUnknown(hardware.getLidarData(1));
        assertUnknown(hardware.getImuData(1));
        assertUnknown(obstacle.getConfig(1));
        assertUnknown(obstacle.getStatus(1));
    }

    @Test
    @DisplayName("别租户写配置/释放 → 404，且不触达下游控制器")
    void otherTenantCannotWriteHardware() {
        TenantContext.setTenantId(OTHER_TENANT);
        assertUnknown(hardware.configureRadar(new HardwareRequests.RadarConfig(
                1, "SECTOR", 0.0, 120.0, 0.0, 10.0, 500.0, 1000, true)));
        assertUnknown(hardware.configureRotor(new HardwareRequests.RotorConfig(
                1, 4, 0.25, 0.1, 8000.0, 1.225)));
        assertUnknown(obstacle.configure(Map.of(
                "sysid", 1,
                "safetyDistanceM", 5.0,
                "emergencyHoverM", 2.0,
                "mode", "BOTH",
                "enabled", true)));
        assertUnknown(obstacle.release(1));

        verifyNoInteractions(radar, rotor, obstacleService);
    }

    @Test
    @DisplayName("本租户可读：有权限进入端点（无数据返回业务 404 而非可见性 404）")
    void ownTenantReachesBusinessLogic() {
        TenantContext.setTenantId(TENANT);
        ResponseEntity<Map<String, Object>> imu = hardware.getImuData(1);
        assertThat(imu.getStatusCode().value()).isEqualTo(404);
        assertThat(imu.getBody().get("error").toString()).contains("no IMU data");

        ResponseEntity<Map<String, Object>> cfg = obstacle.getConfig(1);
        assertThat(cfg.getStatusCode().value()).isEqualTo(404);
        assertThat(cfg.getBody().get("error").toString()).contains("not configured");
    }

    private static void assertUnknown(ResponseEntity<Map<String, Object>> resp) {
        assertThat(resp.getStatusCode().value()).isEqualTo(404);
        assertThat(resp.getBody().get("error").toString()).contains("unknown or not visible");
    }
}
