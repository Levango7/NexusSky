package io.aerofleet.cloud.commadapt;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 连接质量历史台账：按租户 × 日聚合 + 幂等 upsert + 未归属不进台账。 */
@DisplayName("LinkQualityLedgerService — 连接质量日快照聚合")
class LinkQualityLedgerServiceTest {

    private LinkQualityMonitor monitor;
    private DeviceRegistry registry;
    private LinkQualityLedgerRepository repo;
    private LinkQualityLedgerService svc;

    @BeforeEach
    void setUp() {
        monitor = mock(LinkQualityMonitor.class);
        registry = mock(DeviceRegistry.class);
        repo = mock(LinkQualityLedgerRepository.class);
        svc = new LinkQualityLedgerService(monitor, registry, repo);
    }

    private static LinkQuality lq(LinkQuality.LinkType type, double latency,
                                  double bw, double rssi, double loss,
                                  double jitter, int sysid) {
        return new LinkQuality(type, latency, bw, rssi, loss, jitter,
                1_700_000_000_000L, sysid);
    }

    private static CommQualityScore score(int overall, CommQualityScore.Grade grade,
                                          LinkQuality.LinkType best, int sysid) {
        LinkQuality bestLq = lq(best, 10, 1000, -50, 1.0, 2.0, sysid);
        Map<LinkQuality.LinkType, LinkQuality> details = new EnumMap<>(
                LinkQuality.LinkType.class);
        details.put(best, bestLq);
        return new CommQualityScore(overall, grade, best, details);
    }

    @Test
    @DisplayName("单租户单日：聚合均值/等级分布/最优链路/分级标签")
    void snapshotAggregates() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        CommQualityScore a = score(90, CommQualityScore.Grade.A,
                LinkQuality.LinkType.MESH, 1);
        CommQualityScore b = score(70, CommQualityScore.Grade.C,
                LinkQuality.LinkType.CELLULAR, 2);
        when(monitor.getFleetQuality()).thenReturn(List.of(a, b));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<LinkQualityLedgerEntity> captor =
                ArgumentCaptor.forClass(LinkQualityLedgerEntity.class);
        verify(repo).save(captor.capture());
        LinkQualityLedgerEntity row = captor.getValue();
        assertThat(row.getTenantId()).isEqualTo(7);
        assertThat(row.getPeriodDay()).isEqualTo(day);
        assertThat(row.getSampleCount()).isEqualTo(2);
        assertThat(row.getAvgScore()).isEqualTo(80.0);   // (90+70)/2
        assertThat(row.getAvgRssiDbm()).isEqualTo(-50.0); // 两次均 -50
        assertThat(row.getAvgLatencyMs()).isEqualTo(10.0);
        assertThat(row.getAvgPacketLossPct()).isEqualTo(1.0);
        assertThat(row.getAvgJitterMs()).isEqualTo(2.0);
        assertThat(row.getAvgBandwidthKbps()).isEqualTo(1000.0);
        assertThat(row.getGradeA()).isEqualTo(1);
        assertThat(row.getGradeC()).isEqualTo(1);
        assertThat(row.getGradeB()).isZero();
        assertThat(row.getGradeD()).isZero();
        assertThat(row.getGradeF()).isZero();
        assertThat(row.getDominantBestLink()).isEqualTo("MESH");
        assertThat(row.getQualityLabel()).isEqualTo("良好"); // 80 ≥ 80
    }

    @Test
    @DisplayName("未归属（tenantOf null）采样不进台账")
    void unassignedExcluded() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(monitor.getFleetQuality()).thenReturn(
                List.of(score(90, CommQualityScore.Grade.A,
                        LinkQuality.LinkType.MESH, 9)));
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
        when(monitor.getFleetQuality()).thenReturn(
                List.of(score(90, CommQualityScore.Grade.A,
                        LinkQuality.LinkType.MESH, 1)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        LinkQualityLedgerEntity existing = new LinkQualityLedgerEntity();
        existing.setTenantId(7);
        existing.setPeriodDay(day);
        existing.setSampleCount(1);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(existing);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<LinkQualityLedgerEntity> captor =
                ArgumentCaptor.forClass(LinkQualityLedgerEntity.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue()).isSameAs(existing);
        assertThat(captor.getValue().getSampleCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("快照后清理累加器：同日不再重复落账")
    void prunesAfterSnapshot() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(monitor.getFleetQuality()).thenReturn(
                List.of(score(90, CommQualityScore.Grade.A,
                        LinkQuality.LinkType.MESH, 1)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        svc.sampleDay(day);
        assertThat(svc.snapshotDay(day)).isEqualTo(1);

        // 累加器已清理：同日再次快照不再写库
        assertThat(svc.snapshotDay(day)).isZero();
        verify(repo, times(1)).save(org.mockito.ArgumentMatchers.any());
    }
}
