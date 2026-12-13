package io.aerofleet.cloud.env;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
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

/** 遥感设备环境源历史台账：按租户 × 日聚合 + 幂等 upsert + 未归属不进台账。 */
@DisplayName("EnvPayloadLedgerService — 遥感设备环境日快照聚合")
class EnvPayloadLedgerServiceTest {

    private DeviceRegistry registry;
    private EnvPayloadLedgerRepository repo;
    private EnvPayloadLedgerService svc;

    @BeforeEach
    void setUp() {
        registry = mock(DeviceRegistry.class);
        repo = mock(EnvPayloadLedgerRepository.class);
        svc = new EnvPayloadLedgerService(registry, repo);
    }

    private static DroneSnapshot snap(int sysid, double deviceTempC,
                                      double humidity, double windResistance,
                                      int payloadType) {
        DroneSnapshot s = new DroneSnapshot(sysid);
        s.payloadDeviceTempC = deviceTempC;
        s.payloadDeviceHumidity = humidity;
        s.payloadWindResistance = windResistance;
        s.payloadType = payloadType;
        return s;
    }

    @Test
    @DisplayName("单租户单日：聚合均值/峰值/载荷类型分布/主导载荷类型；未上报 PAYLOAD_ENV_STATUS 的机跳过")
    void snapshotAggregates() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        // 第四台机 payloadDeviceTempC 为 NaN（未上报载荷环境帧）→ 跳过
        when(registry.all()).thenReturn(
                List.of(snap(1, 20.0, 60.0, 3.0, 0),  // 热成像
                        snap(2, 30.0, 55.0, 6.0, 0),  // 热成像
                        snap(3, 25.0, 65.0, 9.0, 1),  // 多光谱
                        snap(4, Double.NaN, 0.0, 0.0, -1)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<EnvPayloadLedgerEntity> captor =
                ArgumentCaptor.forClass(EnvPayloadLedgerEntity.class);
        verify(repo).save(captor.capture());
        EnvPayloadLedgerEntity row = captor.getValue();
        assertThat(row.getTenantId()).isEqualTo(7);
        assertThat(row.getPeriodDay()).isEqualTo(day);
        assertThat(row.getSampleCount()).isEqualTo(3); // NaN 机跳过
        assertThat(row.getDroneCount()).isEqualTo(3);
        assertThat(row.getAvgDeviceTempC()).isEqualTo(25.0); // (20+30+25)/3
        assertThat(row.getMaxDeviceTempC()).isEqualTo(30.0);
        assertThat(row.getAvgHumidity()).isEqualTo(60.0); // (60+55+65)/3
        assertThat(row.getAvgWindResistance()).isEqualTo(6.0); // (3+6+9)/3
        assertThat(row.getMaxWindResistance()).isEqualTo(9.0);
        assertThat(row.getDominantPayloadType()).isEqualTo("热成像");
    }

    @Test
    @DisplayName("未归属（tenantOf null）采样不进台账")
    void unassignedExcluded() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(registry.all()).thenReturn(List.of(snap(1, 20.0, 60.0, 3.0, 0)));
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
        when(registry.all()).thenReturn(List.of(snap(1, 20.0, 60.0, 3.0, 0)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        EnvPayloadLedgerEntity existing = new EnvPayloadLedgerEntity();
        existing.setTenantId(7);
        existing.setPeriodDay(day);
        existing.setSampleCount(1);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(existing);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<EnvPayloadLedgerEntity> captor =
                ArgumentCaptor.forClass(EnvPayloadLedgerEntity.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue()).isSameAs(existing);
        assertThat(captor.getValue().getSampleCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("快照后清理累加器：同日不再重复落账")
    void prunesAfterSnapshot() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(registry.all()).thenReturn(List.of(snap(1, 20.0, 60.0, 3.0, 0)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        svc.sampleDay(day);
        assertThat(svc.snapshotDay(day)).isEqualTo(1);

        // 累加器已清理：同日再次快照不再写库
        assertThat(svc.snapshotDay(day)).isZero();
        verify(repo, times(1)).save(org.mockito.ArgumentMatchers.any());
    }
}
