package io.aerofleet.cloud.dock;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 机巢 ↔ 飞机归属校验（PR3b-1 安全底座）。
 * <p>
 * 背景：调度器在无 TenantContext 的线程执行，registry 可见性会退化为全局；
 * 若 dock.droneSysid 被写成别家飞机，自动任务会 arm/起飞别家资产。
 * 本测试钉住注册/OSD 两个写入面的归属校验。
 */
@DisplayName("DockService — 飞机归属校验（PR3b-1）")
class DockOwnershipValidationTest {

    private DockRepository docks;
    private DeviceRegistry registry;
    private DockService service;
    private DockEntity stored;
    private DockGateway gateway;

    @BeforeEach
    void setUp() {
        docks = mock(DockRepository.class);
        gateway = mock(DockGateway.class);
        when(gateway.transportName()).thenReturn("sim");
        service = new DockService(docks,
                mock(DockStateLogRepository.class),
                mock(DockScheduleRepository.class),
                mock(DockRunLogRepository.class),
                new DockStateMachine(),
                gateway,
                new DockProperties());

        registry = new DeviceRegistry();
        DroneSnapshot d7 = registry.registerIfAbsent(7);
        d7.tenantId = 42;
        DroneSnapshot d8 = registry.registerIfAbsent(8);
        d8.tenantId = 43;
        service.deviceRegistry = registry;

        stored = new DockEntity();
        stored.id = 1L;
        stored.sn = "DOCK-001";
        stored.state = DockState.IDLE;
        when(docks.findBySn("DOCK-001")).thenReturn(Optional.of(stored));
        when(docks.save(any(DockEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(docks.findBySn("NEW-1")).thenReturn(Optional.empty());
        when(docks.findBySn("NEW-2")).thenReturn(Optional.empty());
        when(docks.findBySn("NEW-3")).thenReturn(Optional.empty());
        when(docks.findBySn("NEW-4")).thenReturn(Optional.empty());
        when(docks.findById(1L)).thenReturn(Optional.of(stored));
    }

    @Test
    @DisplayName("OSD 写入口：别家租户不可见 → getVisibleBySn 404（不泄露存在性）")
    void osdWriteInvisibleToOtherTenant() {
        stored.tenantId = "42";
        TenantContext.setTenantId(43);
        try {
            assertThatThrownBy(() -> service.getVisibleBySn("DOCK-001"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("unknown dock sn");
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    @DisplayName("PUT /docks/{id}/tenant：租户 ADMIN 不能移入他租户（403）；非数字 400；缺 tenantId 400")
    void dockTenantAssignScopeGuards() throws Exception {
        stored.droneSysid = null;
        stored.tenantId = "1";
        DockController controller = new DockController(service,
                mock(DockMetricsService.class), new com.fasterxml.jackson.databind.ObjectMapper());
        TenantContext.setTenantId(1);
        try {
            ResponseEntity<Map<String, Object>> cross =
                    controller.assignTenant(1L, assignReq("{\"tenantId\":\"2\"}"));
            assertThat(cross.getStatusCode().value()).isEqualTo(403);

            ResponseEntity<Map<String, Object>> bad =
                    controller.assignTenant(1L, assignReq("{\"tenantId\":\"abc\"}"));
            assertThat(bad.getStatusCode().value()).isEqualTo(400);

            ResponseEntity<Map<String, Object>> missing =
                    controller.assignTenant(1L, assignReq("{}"));
            assertThat(missing.getStatusCode().value()).isEqualTo(400);
        } finally {
            TenantContext.clear();
        }
    }

    private static DockRequests.AssignTenant assignReq(String json) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(json, DockRequests.AssignTenant.class);
    }

    @Test
    @DisplayName("管理员改归属：与已绑定飞机归属一致 → 成功；不一致 → 400")
    void assignTenantValidatesBoundDrone() {
        stored.droneSysid = 7; // 属于租户 42
        stored.tenantId = null;

        DockEntity assigned = service.assignTenant(1L, "42");
        assertThat(assigned.tenantId).isEqualTo("42");

        assertThatThrownBy(() -> service.assignTenant(1L, "43"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("belongs to tenant 42");
    }

    @Test
    @DisplayName("管理员改归属：未归属机巢可绑定任意租户（显式管理员动作）")
    void assignTenantForUnboundDock() {
        stored.droneSysid = null;
        stored.tenantId = null;

        DockEntity assigned = service.assignTenant(1L, "9");
        assertThat(assigned.tenantId).isEqualTo("9");
    }

    @Test
    @DisplayName("注册：绑定本租户飞机 → 成功")
    void registerOwnDroneSucceeds() {
        DockEntity d = service.register("dock", "model", "NEW-1", 1.0, 2.0, 7, "42");
        assertThat(d.droneSysid).isEqualTo(7);
        assertThat(d.tenantId).isEqualTo("42");
    }

    @Test
    @DisplayName("注册：绑定别家租户飞机 → 400（IllegalArgumentException）")
    void registerForeignDroneRejected() {
        assertThatThrownBy(() -> service.register("dock", "model", "NEW-2", 1.0, 2.0, 8, "42"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("belongs to tenant 43");
    }

    @Test
    @DisplayName("注册：未知 sysid → 400（不得预绑未来 sysid）")
    void registerUnknownDroneRejected() {
        assertThatThrownBy(() -> service.register("dock", "model", "NEW-3", 1.0, 2.0, 99, "42"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a known device");
    }

    @Test
    @DisplayName("注册：未归属机巢绑定已归属飞机 → 采纳飞机租户")
    void registerAdoptsDroneTenant() {
        DockEntity d = service.register("dock", "model", "NEW-4", 1.0, 2.0, 7, null);
        assertThat(d.tenantId).isEqualTo("42");
    }

    @Test
    @DisplayName("OSD：别家飞机上报 → 忽略该字段、保留旧值、不抛异常")
    void ingestForeignDroneIgnored() {
        stored.tenantId = "42";
        stored.droneSysid = 7;

        DockEntity result = service.ingestOsd("DOCK-001", null, null, null, 8);

        assertThat(result.droneSysid).isEqualTo(7); // 保留旧值
        assertThat(result.tenantId).isEqualTo("42");
    }

    @Test
    @DisplayName("OSD：未知 sysid 上报 → 忽略该字段、保留旧值")
    void ingestUnknownDroneIgnored() {
        stored.tenantId = "42";
        stored.droneSysid = 7;

        DockEntity result = service.ingestOsd("DOCK-001", null, null, null, 99);

        assertThat(result.droneSysid).isEqualTo(7);
    }

    @Test
    @DisplayName("OSD：未归属机巢不会被 OSD 认领（低可信输入不得改归属）")
    void ingestNeverAdoptsTenantForUnassignedDock() {
        stored.tenantId = null;
        stored.droneSysid = null;

        DockEntity result = service.ingestOsd("DOCK-001", null, null, null, 7);

        assertThat(result.droneSysid).isNull(); // 未绑定
        assertThat(result.tenantId).isNull();   // 归属未被 OSD 改变
    }
}
