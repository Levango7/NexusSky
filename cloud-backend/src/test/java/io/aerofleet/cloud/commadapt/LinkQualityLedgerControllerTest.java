package io.aerofleet.cloud.commadapt;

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
 * LinkQualityLedgerController REST 端点单测：租户过滤。
 * 直接实例化 Controller + Service（无 MockMvc）。
 */
@DisplayName("LinkQualityLedgerController 连接质量历史 REST 端点")
class LinkQualityLedgerControllerTest {

    private LinkQualityLedgerService service;
    private LinkQualityLedgerController controller;

    @BeforeEach
    void setUp() {
        service = mock(LinkQualityLedgerService.class);
        controller = new LinkQualityLedgerController(service);
    }

    @AfterEach
    void tearDown() {
        TenantContext.setTenantId(null);
    }

    @Test
    @DisplayName("租户用户：本租户快照")
    void tenantScoped() {
        TenantContext.setTenantId(7);
        LinkQualityLedgerEntity row = new LinkQualityLedgerEntity();
        row.setTenantId(7);
        row.setPeriodDay(LocalDate.of(2026, 12, 9));
        row.setSampleCount(288);
        row.setAvgScore(80.0);
        row.setAvgRssiDbm(-50.0);
        row.setAvgLatencyMs(10.0);
        row.setAvgPacketLossPct(1.0);
        row.setAvgJitterMs(2.0);
        row.setAvgBandwidthKbps(1000.0);
        row.setGradeA(1);
        row.setGradeB(0);
        row.setGradeC(1);
        row.setGradeD(0);
        row.setGradeF(0);
        row.setDominantBestLink("MESH");
        row.setQualityLabel("良好");
        row.setComputedAt(1_700_000_000_000L);
        when(service.historyOf(7)).thenReturn(List.of(row));

        ResponseEntity<Map<String, Object>> resp = controller.list();

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("tenantId")).isEqualTo(7);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> linkQuality =
                (List<Map<String, Object>>) resp.getBody().get("linkQuality");
        assertThat(linkQuality).hasSize(1);
        assertThat(linkQuality.get(0).get("periodDay")).isEqualTo("2026-12-09");
        assertThat(linkQuality.get(0).get("sampleCount")).isEqualTo(288);
        assertThat(linkQuality.get(0).get("avgScore")).isEqualTo(80.0);
        assertThat(linkQuality.get(0).get("dominantBestLink")).isEqualTo("MESH");
        assertThat(linkQuality.get(0).get("qualityLabel")).isEqualTo("良好");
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
        List<Map<String, Object>> linkQuality =
                (List<Map<String, Object>>) resp.getBody().get("linkQuality");
        assertThat(linkQuality).isEmpty();
    }
}
