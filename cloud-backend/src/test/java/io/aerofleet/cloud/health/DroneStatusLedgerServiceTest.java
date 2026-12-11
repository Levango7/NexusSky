package io.aerofleet.cloud.health;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 无人机状态历史台账：按租户 × 日聚合 + 幂等 upsert + 未归属不进台账。 */
@DisplayName("DroneStatusLedgerService — 无人机状态日快照聚合")
class DroneStatusLedgerServiceTest {

    private HealthMonitorService monitor;
    private DeviceRegistry registry;
    private DroneStatusLedgerRepository repo;
    private DroneStatusLedgerService svc;

    @BeforeEach
    void setUp() {
        monitor = mock(HealthMonitorService.class);
        registry = mock(DeviceRegistry.class);
        repo = mock(DroneStatusLedgerRepository.class);
        svc = new DroneStatusLedgerService(monitor, registry, repo);
    }

    private static HealthScore score(int overall, HealthScore.Grade grade,
                                      int sysid) {
        return new HealthScore(sysid, 1_700_000_000_000L, overall, grade, null);
    }

    @Test
    @DisplayName("单租户单日：聚合均值/等级分布/状态计数/主导等级/分级标签")
    void snapshotAggregates() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(monitor.getFleetScores()).thenReturn(
                List.of(score(90, HealthScore.Grade.A, 1),
                        score(70, HealthScore.Grade.C, 2)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<DroneStatusLedgerEntity> captor =
                ArgumentCaptor.forClass(DroneStatusLedgerEntity.class);
        verify(repo).save(captor.capture());
        DroneStatusLedgerEntity row = captor.getValue();
        assertThat(row.getTenantId()).isEqualTo(7);
        assertThat(row.getPeriodDay()).isEqualTo(day);
        assertThat(row.getSampleCount()).isEqualTo(2);
        assertThat(row.getDroneCount()).isEqualTo(2);
        assertThat(row.getAvgScore()).isEqualTo(80.0);   // (90+70)/2
        assertThat(row.getGradeA()).isEqualTo(1);
        assertThat(row.getGradeC()).isEqualTo(1);
        assertThat(row.getGradeB()).isZero();
        assertThat(row.getGradeD()).isZero();
        assertThat(row.getGradeF()).isZero();
        assertThat(row.getStatusHealthy()).isEqualTo(1); // 90 ≥ 80
        assertThat(row.getStatusWarning()).isEqualTo(1); // 70 ∈ 60-79
        assertThat(row.getStatusCritical()).isZero();
        assertThat(row.getDominantGrade()).isEqualTo("A");
        assertThat(row.getStatusLabel()).isEqualTo("良好"); // 80 ≥ 80
    }

    @Test
    @DisplayName("未归属（tenantOf null）采样不进台账")
    void unassignedExcluded() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(monitor.getFleetScores()).thenReturn(
                List.of(score(90, HealthScore.Grade.A, 9)));
        when(registry.tenantOf(anyInt())).thenReturn(null);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isZero();
        verify(repo, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("幂等 upsert：已存在快照被更新而非重复插入")
    void upsertExisting() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(monitor.getFleetScores()).thenReturn(
                List.of(score(90, HealthScore.Grade.A, 1)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        DroneStatusLedgerEntity existing = new DroneStatusLedgerEntity();
        existing.setTenantId(7);
        existing.setPeriodDay(day);
        existing.setSampleCount(1);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(existing);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<DroneStatusLedgerEntity> captor =
                ArgumentCaptor.forClass(DroneStatusLedgerEntity.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue()).isSameAs(existing);
        assertThat(captor.getValue().getSampleCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("快照后清理累加器：同日不再重复落账")
    void prunesAfterSnapshot() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(monitor.getFleetScores()).thenReturn(
                List.of(score(90, HealthScore.Grade.A, 1)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        svc.sampleDay(day);
        assertThat(svc.snapshotDay(day)).isEqualTo(1);

        // 累加器已清理：同日再次快照不再写库
        assertThat(svc.snapshotDay(day)).isZero();
        verify(repo, times(1)).save(org.mockito.ArgumentMatchers.any());
    }
}
