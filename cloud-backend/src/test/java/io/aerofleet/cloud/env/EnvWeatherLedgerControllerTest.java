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
 * EnvWeatherLedgerController REST 端点单测：租户过滤。
 * 直接实例化 Controller + Service（无 MockMvc）。
 */
@DisplayName("EnvWeatherLedgerController 环境气象历史 REST 端点")
class EnvWeatherLedgerControllerTest {

    private EnvWeatherLedgerService service;
    private EnvWeatherLedgerController controller;

    @BeforeEach
    void setUp() {
        service = mock(EnvWeatherLedgerService.class);
        controller = new EnvWeatherLedgerController(service);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(null);
    }

    @Test
    @DisplayName("租户用户：本租户快照")
    void tenantScoped() {
        TenantContext.setTenantId(7);
        EnvWeatherLedgerEntity row = new EnvWeatherLedgerEntity();
        row.setTenantId(7);
        row.setPeriodDay(LocalDate.of(2026, 12, 9));
        row.setSampleCount(288);
        row.setDroneCount(4);
        row.setClearCount(1);
        row.setCloudyCount(0);
        row.setRainCount(1);
        row.setSnowCount(0);
        row.setFogCount(2);
        row.setDominantWeather("雾");
        row.setAvgTemperature(25.0);
        row.setAvgHumidity(60.0);
        row.setAvgWindSpeed(5.0);
        row.setAvgWindDirection(90.0);
        row.setAvgGust(8.0);
        row.setAvgVisibility(3000.0);
        row.setAvgRainRate(10.0);
        row.setComputedAt(1_700_000_000_000L);
        when(service.historyOf(7)).thenReturn(List.of(row));

        ResponseEntity<Map<String, Object>> resp = controller.list();

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("tenantId")).isEqualTo(7);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> envWeather =
                (List<Map<String, Object>>) resp.getBody().get("envWeather");
        assertThat(envWeather).hasSize(1);
        assertThat(envWeather.get(0).get("periodDay")).isEqualTo("2026-12-09");
        assertThat(envWeather.get(0).get("sampleCount")).isEqualTo(288);
        assertThat(envWeather.get(0).get("droneCount")).isEqualTo(4);
        assertThat(envWeather.get(0).get("dominantWeather")).isEqualTo("雾");
        assertThat(envWeather.get(0).get("avgTemperature")).isEqualTo(25.0);
        assertThat(envWeather.get(0).get("avgVisibility")).isEqualTo(3000.0);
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
        List<Map<String, Object>> envWeather =
                (List<Map<String, Object>>) resp.getBody().get("envWeather");
        assertThat(envWeather).isEmpty();
    }
}
