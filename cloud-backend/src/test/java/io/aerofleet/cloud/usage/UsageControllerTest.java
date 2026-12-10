package io.aerofleet.cloud.usage;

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
 * UsageController REST 端点单测：租户过滤。
 * 直接实例化 Controller + Service（无 MockMvc）。
 */
@DisplayName("UsageController 计量台账 REST 端点")
class UsageControllerTest {

    private UsageMeteringService service;
    private UsageController controller;

    @BeforeEach
    void setUp() {
        service = mock(UsageMeteringService.class);
        controller = new UsageController(service);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(null);
    }

    @Test
    @DisplayName("租户用户：本租户快照")
    void tenantScoped() {
        TenantContext.setTenantId(7);
        UsageMeteringEntity row = new UsageMeteringEntity();
        row.setTenantId(7);
        row.setPeriodDay(LocalDate.of(2026, 12, 9));
        row.setSorties(2);
        row.setFlightSeconds(120);
        row.setDistanceM(750.0);
        row.setBatteryUsedPct(20);
        row.setDefects(1);
        row.setComputedAt(1_700_000_000_000L);
        when(service.historyOf(7)).thenReturn(List.of(row));

        ResponseEntity<Map<String, Object>> resp = controller.list();

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("tenantId")).isEqualTo(7);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> usage =
                (List<Map<String, Object>>) resp.getBody().get("usage");
        assertThat(usage).hasSize(1);
        assertThat(usage.get(0).get("periodDay")).isEqualTo("2026-12-09");
        assertThat(usage.get(0).get("sorties")).isEqualTo(2);
        assertThat(usage.get(0).get("flightSeconds")).isEqualTo(120L);
        assertThat(usage.get(0).get("distanceM")).isEqualTo(750.0);
        assertThat(usage.get(0).get("defects")).isEqualTo(1);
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
        List<Map<String, Object>> usage =
                (List<Map<String, Object>>) resp.getBody().get("usage");
        assertThat(usage).isEmpty();
    }
}
