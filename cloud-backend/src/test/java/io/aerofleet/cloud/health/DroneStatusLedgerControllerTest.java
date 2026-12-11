package io.aerofleet.cloud.health;

import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * DroneStatusLedgerController REST 端点单测：租户过滤。
 * 直接实例化 Controller + Service（无 MockMvc）。
 */
@DisplayName("DroneStatusLedgerController 无人机状态历史 REST 端点")
class DroneStatusLedgerControllerTest {

    private DroneStatusLedgerService service;
    private DroneStatusLedgerController controller;

    @BeforeEach
    void setUp() {
        service = mock(DroneStatusLedgerService.class);
        controller = new DroneStatusLedgerController(service);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(null);
    }

    @Test
    @DisplayName("租户用户：本租户快照")
    void tenantScoped() {
        TenantContext.setTenantId(7);
        DroneStatusLedgerEntity row = new DroneStatusLedgerEntity();
        row.setTenantId(7);
        row.setPeriodDay(LocalDate.of(2026, 12, 9));
        row.setSampleCount(288);
        row.setDroneCount(4);
        row.setAvgScore(80.0);
        row.setGradeA(1);
        row.setGradeB(0);
        row.setGradeC(1);
        row.setGradeD(0);
        row.setGradeF(0);
        row.setStatusHealthy(1);
        row.setStatusWarning(1);
        row.setStatusCritical(0);
        row.setDominantGrade("A");
        row.setStatusLabel("良好");
        row.setComputedAt(1_700_000_000_000L);
        when(service.historyOf(7)).thenReturn(List.of(row));

        ResponseEntity<Map<String, Object>> resp = controller.list();

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("tenantId")).isEqualTo(7);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> droneStatus =
                (List<Map<String, Object>>) resp.getBody().get("droneStatus");
        assertThat(droneStatus).hasSize(1);
        assertThat(droneStatus.get(0).get("periodDay")).isEqualTo("2026-12-09");
        assertThat(droneStatus.get(0).get("sampleCount")).isEqualTo(288);
        assertThat(droneStatus.get(0).get("droneCount")).isEqualTo(4);
        assertThat(droneStatus.get(0).get("avgScore")).isEqualTo(80.0);
        assertThat(droneStatus.get(0).get("dominantGrade")).isEqualTo("A");
        assertThat(droneStatus.get(0).get("statusLabel")).isEqualTo("良好");
    }

    @Test
    @DisplayName("全局管理员：返回全部租户")
    void globalAdmin() {
        TenantContext.setTenantId(null);
        when(service.historyOf(null)).thenReturn(List.of());

        ResponseEntity<Map<String, Object>> resp = controller.list();

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("tenantId")).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> droneStatus =
                (List<Map<String, Object>>) resp.getBody().get("droneStatus");
        assertThat(droneStatus).isEmpty();
    }
}
