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

/** 环境气象条件历史台账：按租户 × 日聚合 + 幂等 upsert + 未归属不进台账。 */
@DisplayName("EnvWeatherLedgerService — 环境气象日快照聚合")
class EnvWeatherLedgerServiceTest {

    private DeviceRegistry registry;
    private EnvWeatherLedgerRepository repo;
    private EnvWeatherLedgerService svc;

    @BeforeEach
    void setUp() {
        registry = mock(DeviceRegistry.class);
        repo = mock(EnvWeatherLedgerRepository.class);
        svc = new EnvWeatherLedgerService(registry, repo);
    }

    private static DroneSnapshot snap(int sysid, double temperature,
                                      int weather) {
        DroneSnapshot s = new DroneSnapshot(sysid);
        s.envTemperature = temperature;
        s.envHumidity = 60.0;
        s.envWindSpeed = 5.0;
        s.envWindDirection = 90.0;
        s.envGust = 8.0;
        s.envWeather = weather;
        s.envVisibility = 3000;
        s.envRainRate = 10;
        return s;
    }

    @Test
    @DisplayName("单租户单日：聚合均值/天气码分布/主导天气；未上报 ENVIRONMENT_STATUS 的机跳过")
    void snapshotAggregates() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        // 第四台机 envTemperature 为 NaN（未上报环境帧）→ 跳过
        when(registry.all()).thenReturn(
                List.of(snap(1, 20.0, 2),   // 雨
                        snap(2, 30.0, 2),   // 雨
                        snap(3, 25.0, 0),   // 晴朗
                        snap(4, Double.NaN, 4)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<EnvWeatherLedgerEntity> captor =
                ArgumentCaptor.forClass(EnvWeatherLedgerEntity.class);
        verify(repo).save(captor.capture());
        EnvWeatherLedgerEntity row = captor.getValue();
        assertThat(row.getTenantId()).isEqualTo(7);
        assertThat(row.getPeriodDay()).isEqualTo(day);
        assertThat(row.getSampleCount()).isEqualTo(3); // NaN 机跳过
        assertThat(row.getDroneCount()).isEqualTo(3);
        assertThat(row.getRainCount()).isEqualTo(2);
        assertThat(row.getClearCount()).isEqualTo(1);
        assertThat(row.getCloudyCount()).isZero();
        assertThat(row.getSnowCount()).isZero();
        assertThat(row.getFogCount()).isZero();
        assertThat(row.getDominantWeather()).isEqualTo("雨");
        assertThat(row.getAvgTemperature()).isEqualTo(25.0); // (20+30+25)/3
        assertThat(row.getAvgHumidity()).isEqualTo(60.0);
        assertThat(row.getAvgWindSpeed()).isEqualTo(5.0);
        assertThat(row.getAvgWindDirection()).isEqualTo(90.0);
        assertThat(row.getAvgGust()).isEqualTo(8.0);
        assertThat(row.getAvgVisibility()).isEqualTo(3000.0);
        assertThat(row.getAvgRainRate()).isEqualTo(10.0);
    }

    @Test
    @DisplayName("未归属（tenantOf null）采样不进台账")
    void unassignedExcluded() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(registry.all()).thenReturn(List.of(snap(1, 20.0, 2)));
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
        when(registry.all()).thenReturn(List.of(snap(1, 20.0, 2)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        EnvWeatherLedgerEntity existing = new EnvWeatherLedgerEntity();
        existing.setTenantId(7);
        existing.setPeriodDay(day);
        existing.setSampleCount(1);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(existing);

        svc.sampleDay(day);
        int written = svc.snapshotDay(day);

        assertThat(written).isEqualTo(1);
        ArgumentCaptor<EnvWeatherLedgerEntity> captor =
                ArgumentCaptor.forClass(EnvWeatherLedgerEntity.class);
        verify(repo).save(captor.capture());
        assertThat(captor.getValue()).isSameAs(existing);
        assertThat(captor.getValue().getSampleCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("快照后清理累加器：同日不再重复落账")
    void prunesAfterSnapshot() {
        LocalDate day = LocalDate.of(2026, 12, 9);
        when(registry.all()).thenReturn(List.of(snap(1, 20.0, 2)));
        when(registry.tenantOf(anyInt())).thenReturn(7);
        when(repo.findByTenantIdAndPeriodDay(7, day)).thenReturn(null);

        svc.sampleDay(day);
        assertThat(svc.snapshotDay(day)).isEqualTo(1);

        // 累加器已清理：同日再次快照不再写库
        assertThat(svc.snapshotDay(day)).isZero();
        verify(repo, times(1)).save(org.mockito.ArgumentMatchers.any());
    }
}
