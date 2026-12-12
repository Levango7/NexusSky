package io.aerofleet.cloud.env;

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
 * EnvPayloadLedgerController REST 端点单测：租户过滤。
 * 直接实例化 Controller + Service（无 MockMvc）。
 */
@DisplayName("EnvPayloadLedgerController 遥感设备环境历史 REST 端点")
class EnvPayloadLedgerControllerTest {

    private EnvPayloadLedgerService service;
    private EnvPayloadLedgerController controller;

    @BeforeEach
    void setUp() {
        service = mock(EnvPayloadLedgerService.class);
        controller = new EnvPayloadLedgerController(service);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(null);
    }

    @Test
    @DisplayName("租户用户：本租户快照")
    void tenantScoped() {
        TenantContext.setTenantId(7);
        EnvPayloadLedgerEntity row = new EnvPayloadLedgerEntity();
        row.setTenantId(7);
        row.setPeriodDay(LocalDate.of(2026, 12, 9));
        row.setSampleCount(288);
        row.setDroneCount(4);
        row.setAvgDeviceTempC(25.0);
        row.setMaxDeviceTempC(31.5);
        row.setAvgHumidity(60.0);
        row.setAvgWindResistance(6.0);
        row.setMaxWindResistance(9.0);
        row.setDominantPayloadType("热成像");
        row.setComputedAt(1_700_000_000_000L);
        when(service.historyOf(7)).thenReturn(List.of(row));

        ResponseEntity<Map<String, Object>> resp = controller.list();

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("tenantId")).isEqualTo(7);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> payloadEnv =
                (List<Map<String, Object>>) resp.getBody().get("payloadEnv");
        assertThat(payloadEnv).hasSize(1);
        assertThat(payloadEnv.get(0).get("periodDay")).isEqualTo("2026-12-09");
        assertThat(payloadEnv.get(0).get("sampleCount")).isEqualTo(288);
        assertThat(payloadEnv.get(0).get("droneCount")).isEqualTo(4);
        assertThat(payloadEnv.get(0).get("dominantPayloadType")).isEqualTo("热成像");
        assertThat(payloadEnv.get(0).get("avgDeviceTempC")).isEqualTo(25.0);
        assertThat(payloadEnv.get(0).get("maxWindResistance")).isEqualTo(9.0);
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
        List<Map<String, Object>> payloadEnv =
                (List<Map<String, Object>>) resp.getBody().get("payloadEnv");
        assertThat(payloadEnv).isEmpty();
    }
}
