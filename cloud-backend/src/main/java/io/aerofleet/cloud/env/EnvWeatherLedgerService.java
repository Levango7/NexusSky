package io.aerofleet.cloud.env;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 环境气象条件历史台账：按租户 × 日聚合机队环境气象采样，
 * 做幂等 upsert 快照，覆盖 {@link DroneSnapshot} 仅内存快照、
 * 重启即失的缺口（账单级历史与计费读取）。
 *
 * <p>采样不触碰摄入热路径：每 5 分钟读取机队当前环境快照，
 * 按 {@link DeviceRegistry#tenantOf(int)} 解析归属租户，逐日
 * 逐租户在内存累加；每日 03:25 对前一自然日做幂等 upsert
 * 快照（错开 03:15 的计量台账/连接质量与 03:20 的无人机状态、
 * 03:30 的保留清理——Boot 默认调度器单线程）。未归属
 * （tenantId 为 null）的采样不进台账——计费只对真实租户。
 *
 * <p>天气码语义（{@link #weatherName(int)}）：0 晴朗 / 1 多云 /
 * 2 雨 / 3 雪 / 4 雾，与 drone-sim {@code Weather} 枚举及
 * ENVIRONMENT_STATUS.weather 字段一致。
 */
@Component
public class EnvWeatherLedgerService {

    private static final Logger log = LoggerFactory.getLogger(EnvWeatherLedgerService.class);

    private final DeviceRegistry registry;
    private final EnvWeatherLedgerRepository repo;

    /** 逐日逐租户的采样累加器：day → tenantId → 累加器。 */
    private final Map<LocalDate, Map<Integer, Acc>> acc = new ConcurrentHashMap<>();

    public EnvWeatherLedgerService(DeviceRegistry registry,
                                   EnvWeatherLedgerRepository repo) {
        this.registry = registry;
        this.repo = repo;
    }

    /** 定时采样入口：把机队当前环境快照累积进当日聚合器。 */
    @Scheduled(fixedDelayString = "${aerofleet.env.ledger-sample-interval-ms:300000}")
    public void sampleNow() {
        sampleDay(LocalDate.now(ZoneId.systemDefault()));
    }

    /** 对给定自然日累积一次采样（按租户）。 */
    public void sampleDay(LocalDate day) {
        for (DroneSnapshot s : registry.all()) {
            if (Double.isNaN(s.envTemperature)) {
                continue; // 尚未上报 ENVIRONMENT_STATUS 的机不计入
            }
            Integer tenant = registry.tenantOf(s.sysid);
            if (tenant == null) {
                continue; // 未归属不进台账
            }
            acc.computeIfAbsent(day, k -> new ConcurrentHashMap<>())
                    .computeIfAbsent(tenant, k -> new Acc())
                    .add(s);
        }
    }

    /** 定时快照入口：对前一自然日做幂等 upsert。 */
    @Scheduled(cron = "0 25 3 * * *")
    public void snapshotYesterday() {
        snapshotDay(LocalDate.now(ZoneId.systemDefault()).minusDays(1));
    }

    /**
     * 对给定自然日做幂等快照：按租户聚合当日采样均值/天气码
     * 分布/主导天气，已存在则更新、不存在则插入。
     * 返回落账的租户数。
     */
    public int snapshotDay(LocalDate day) {
        Map<Integer, Acc> byTenant = acc.get(day);
        if (byTenant == null || byTenant.isEmpty()) {
            return 0;
        }

        int written = 0;
        for (Map.Entry<Integer, Acc> e : byTenant.entrySet()) {
            int tenantId = e.getKey();
            Acc a = e.getValue();

            EnvWeatherLedgerEntity row = repo.findByTenantIdAndPeriodDay(tenantId, day);
            boolean existed = row != null;
            if (row == null) {
                row = new EnvWeatherLedgerEntity();
                row.setTenantId(tenantId);
                row.setPeriodDay(day);
            }
            row.setSampleCount(a.count);
            row.setDroneCount(a.droneIds.size());
            row.setClearCount(a.clearCount);
            row.setCloudyCount(a.cloudyCount);
            row.setRainCount(a.rainCount);
            row.setSnowCount(a.snowCount);
            row.setFogCount(a.fogCount);
            row.setDominantWeather(a.dominantWeather());
            row.setAvgTemperature(round2(a.sumTemperature / a.count));
            row.setAvgHumidity(round2(a.sumHumidity / a.count));
            row.setAvgWindSpeed(round2(a.sumWindSpeed / a.count));
            row.setAvgWindDirection(round2(a.sumWindDirection / a.count));
            row.setAvgGust(round2(a.sumGust / a.count));
            row.setAvgVisibility(round2(a.sumVisibility / a.count));
            row.setAvgRainRate(round2(a.sumRainRate / a.count));
            row.setComputedAt(Instant.now().toEpochMilli());
            repo.save(row);
            written++;
            log.info("env weather ledger: tenant={} day={} samples={} drones={} dominant={} ({})",
                    tenantId, day, a.count, a.droneIds.size(),
                    row.getDominantWeather(), existed ? "upserted" : "inserted");
        }
        // 清理已落账的日（及更早），防累加器无界增长
        acc.keySet().removeIf(d -> !d.isAfter(day));
        return written;
    }

    /** 租户环境气象历史（按日升序）。 */
    public List<EnvWeatherLedgerEntity> historyOf(Integer tenantId) {
        if (tenantId == null) {
            return repo.findAllByOrderByPeriodDayAscTenantIdAsc();
        }
        return repo.findByTenantIdOrderByPeriodDayAsc(tenantId);
    }

    /** 天气码 → 天气名（0 晴朗 / 1 多云 / 2 雨 / 3 雪 / 4 雾）。 */
    static String weatherName(int code) {
        return switch (code) {
            case 0 -> "晴朗";
            case 1 -> "多云";
            case 2 -> "雨";
            case 3 -> "雪";
            case 4 -> "雾";
            default -> "未知";
        };
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** 单租户单日采样累加器。 */
    private static final class Acc {
        int count;
        Set<Integer> droneIds = new HashSet<>();
        int clearCount;
        int cloudyCount;
        int rainCount;
        int snowCount;
        int fogCount;
        Map<WeatherCode, Integer> weatherCounts = new EnumMap<>(WeatherCode.class);
        double sumTemperature;
        double sumHumidity;
        double sumWindSpeed;
        double sumWindDirection;
        double sumGust;
        double sumVisibility;
        double sumRainRate;

        void add(DroneSnapshot s) {
            count++;
            droneIds.add(s.sysid);
            sumTemperature += s.envTemperature;
            sumHumidity += s.envHumidity;
            sumWindSpeed += s.envWindSpeed;
            sumWindDirection += s.envWindDirection;
            sumGust += s.envGust;
            sumVisibility += s.envVisibility;
            sumRainRate += s.envRainRate;

            WeatherCode w = WeatherCode.of(s.envWeather);
            switch (w) {
                case CLEAR -> clearCount++;
                case CLOUDY -> cloudyCount++;
                case RAIN -> rainCount++;
                case SNOW -> snowCount++;
                case FOG -> fogCount++;
            }
            weatherCounts.merge(w, 1, Integer::sum);
        }

        String dominantWeather() {
            return weatherCounts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(e -> weatherName(e.getKey().code))
                    .orElse(weatherName(WeatherCode.CLEAR.code));
        }
    }

    /** 天气码枚举（与 drone-sim Weather / ENVIRONMENT_STATUS.weather 一致）。 */
    private enum WeatherCode {
        CLEAR(0), CLOUDY(1), RAIN(2), SNOW(3), FOG(4);

        final int code;

        WeatherCode(int code) {
            this.code = code;
        }

        static WeatherCode of(int code) {
            for (WeatherCode w : values()) {
                if (w.code == code) {
                    return w;
                }
            }
            return CLEAR; // 未知码回退晴朗（与 Weather.of 同纪律）
        }
    }
}
