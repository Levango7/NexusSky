package io.aerofleet.cloud.usage;

import io.aerofleet.cloud.report.OperationsReportService;
import io.aerofleet.cloud.report.OperationsReportService.Sortie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 计量台账：按租户 × 日聚合 + 幂等 upsert + 未归属不进台账。 */
@DisplayName("UsageMeteringService — 计量快照聚合")
class UsageMeteringServiceTest {

    private OperationsReportService report;
    private UsageMeteringRepository repo;
    private UsageMeteringService svc;

    @BeforeEach
    void setUp() {
        report = mock(OperationsReportService.class);
        repo = mock(UsageMeteringRepository.class);
        svc = new UsageMeteringService(report, repo);
    }

    @Test
    @DisplayName("单租户单日：聚合架次/时长/里程/能耗/缺陷")
    void snapshotAggregates() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        Sortie s1 = new Sortie(9, 7, 0, 60_000, 1.0, 0.5, 90, 80, 10, "MISSION");
        Sortie s2 = new Sortie(9, 7, 120_000, 180_000, 1.0, 0.25, 80, 70, 10, "MISSION");
        when(report.sortiesOf(any(), any())).thenReturn(List.of(s1, s2));
        when(report.defectsByTenant(any(), any())).thenReturn(Map.of("7", 2));
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<UsageMeteringEntity> captor =
                ArgumentCaptor.forClass(UsageMeteringEntity.class);
        verify(repo).save(captor.capture());
        UsageMeteringEntity row = captor.getValue();
        assertThat(row.getTenantId()).isEqualTo(7);
        assertThat(row.getPeriodDay()).isEqualTo(day);
        assertThat(row.getSorties()).isEqualTo(2);
        assertThat(row.getFlightSeconds()).isEqualTo(120); // 2 分钟
        assertThat(row.getDistanceM()).isEqualTo(750.0);  // 0.75 km
        assertThat(row.getBatteryUsedPct()).isEqualTo(20);
        assertThat(row.getDefects()).isEqualTo(2);
    }

    @Test
    @DisplayName("未归属（tenantId null）架次不进台账")
    void unassignedExcluded() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        Sortie unassigned = new Sortie(9, null, 0, 60_000, 1.0, 0.5, 90, 80, 10, "MISSION");
        when(report.sortiesOf(any(), any())).thenReturn(List.of(unassigned));
        when(report.defectsByTenant(any(), any())).thenReturn(Map.of());

        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(0);
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("幂等 upsert：已存在快照被更新而非重复插入")
    void upsertExisting() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        Sortie s1 = new Sortie(9, 7, 0, 60_000, 1.0, 0.5, 90, 80, 10, "MISSION");
        when(report.sortiesOf(any(), any())).thenReturn(List.of(s1));
        when(report.defectsByTenant(any(), any())).thenReturn(Map.of("7", 1));
        UsageMeteringEntity existing = new UsageMeteringEntity();
        existing.setTenantId(7);
        existing.setPeriodDay(day);
        existing.setSorties(1);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(existing);

        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<UsageMeteringEntity> captor =
                ArgumentCaptor.forClass(UsageMeteringEntity.class);
        verify(repo).save(captor.capture());
        // upsert：更新的是既有的同一实例，而非新建插入
        assertThat(captor.getValue()).isSameAs(existing);
        assertThat(captor.getValue().getSorties()).isEqualTo(1);
        assertThat(captor.getValue().getDefects()).isEqualTo(1);
    }

    @Test
    @DisplayName("多租户各自落账")
    void multiTenant() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        Sortie a = new Sortie(1, 7, 0, 60_000, 1.0, 0.5, 90, 80, 10, "MISSION");
        Sortie b = new Sortie(2, 8, 0, 60_000, 1.0, 0.25, 90, 80, 10, "MISSION");
        when(report.sortiesOf(any(), any())).thenReturn(List.of(a, b));
        when(report.defectsByTenant(any(), any())).thenReturn(Map.of("7", 1, "8", 3));

        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(2);
        verify(repo, times(2)).save(any());
    }
}
