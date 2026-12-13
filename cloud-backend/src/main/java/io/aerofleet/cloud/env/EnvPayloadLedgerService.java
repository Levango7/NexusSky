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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 遥感设备环境源历史台账：按租户 × 日聚合机队遥感载荷设备
 * 环境采样，做幂等 upsert 快照，覆盖 {@link DroneSnapshot}
 * 仅内存快照、重启即失的缺口（账单级历史与计费读取）。
 *
 * <p>采样不触碰摄入热路径：每 5 分钟读取机队当前载荷设备
 * 环境快照，按 {@link DeviceRegistry#tenantOf(int)} 解析归属
 * 租户，逐日逐租户在内存累加；每日 03:35 对前一自然日做幂等
 * upsert 快照（错开 03:15 的计量台账/连接质量、03:20 的无人机
 * 状态、03:25 的环境气象、03:30 的保留清理——Boot 默认调度器
 * 单线程）。未归属（tenantId 为 null）的采样不进台账——计费
 * 只对真实租户。
 *
 * <p>载荷类型语义（{@link #payloadTypeName(int)}）：0 热成像 /
 * 1 多光谱 / 2 激光雷达 / 3 RGB，与 drone-sim 装配的遥感源一致。
 */
@Component
public class EnvPayloadLedgerService {

    private static final Logger log = LoggerFactory.getLogger(EnvPayloadLedgerService.class);

    private final DeviceRegistry registry;
    private final EnvPayloadLedgerRepository repo;

    /** 逐日逐租户的采样累加器：day → tenantId → 累加器。 */
    private final Map<LocalDate, Map<Integer, Acc>> acc = new ConcurrentHashMap<>();

    public EnvPayloadLedgerService(DeviceRegistry registry,
                                   EnvPayloadLedgerRepository repo) {
        this.registry = registry;
        this.repo = repo;
    }

    /** 定时采样入口：把机队当前载荷设备环境快照累积进当日聚合器。 */
    @Scheduled(fixedDelayString = "${aerofleet.payload.env.ledger-sample-interval-ms:300000}")
    public void sampleNow() {
        sampleDay(LocalDate.now(ZoneId.systemDefault()));
    }

    /** 对给定自然日累积一次采样（按租户）。 */
    public void sampleDay(LocalDate day) {
        for (DroneSnapshot s : registry.all()) {
            if (Double.isNaN(s.payloadDeviceTempC)) {
                continue; // 尚未上报 PAYLOAD_ENV_STATUS 的机不计入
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
    @Scheduled(cron = "0 35 3 * * *")
    public void snapshotYesterday() {
        snapshotDay(LocalDate.now(ZoneId.systemDefault()).minusDays(1));
    }

    /**
     * 对给定自然日做幂等快照：按租户聚合当日采样均值/峰值/
     * 载荷类型分布/主导载荷类型，已存在则更新、不存在则插入。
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

            EnvPayloadLedgerEntity row = repo.findByTenantIdAndPeriodDay(tenantId, day);
            boolean existed = row != null;
            if (row == null) {
                row = new EnvPayloadLedgerEntity();
                row.setTenantId(tenantId);
                row.setPeriodDay(day);
            }
            row.setSampleCount(a.count);
            row.setDroneCount(a.droneIds.size());
            row.setAvgDeviceTempC(round2(a.sumDeviceTempC / a.count));
            row.setMaxDeviceTempC(round2(a.maxDeviceTempC));
            row.setAvgHumidity(round2(a.sumHumidity / a.count));
            row.setAvgWindResistance(round2(a.sumWindResistance / a.count));
            row.setMaxWindResistance(round2(a.maxWindResistance));
            row.setDominantPayloadType(a.dominantPayloadType());
            row.setComputedAt(Instant.now().toEpochMilli());
            repo.save(row);
            written++;
            log.info("env payload ledger: tenant={} day={} samples={} drones={} dominant={} ({})",
                    tenantId, day, a.count, a.droneIds.size(),
                    row.getDominantPayloadType(), existed ? "upserted" : "inserted");
        }
        // 清理已落账的日（及更早），防累加器无界增长
        acc.keySet().removeIf(d -> !d.isAfter(day));
        return written;
    }

    /** 租户遥感设备环境历史（按日升序）。 */
    public List<EnvPayloadLedgerEntity> historyOf(Integer tenantId) {
        if (tenantId == null) {
            return repo.findAllByOrderByPeriodDayAscTenantIdAsc();
        }
        return repo.findByTenantIdOrderByPeriodDayAsc(tenantId);
    }

    /** 载荷类型码 → 载荷类型名（0 热成像 / 1 多光谱 / 2 激光雷达 / 3 RGB）。 */
    static String payloadTypeName(int code) {
        return switch (code) {
            case 0 -> "热成像";
            case 1 -> "多光谱";
            case 2 -> "激光雷达";
            case 3 -> "RGB";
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
        double sumDeviceTempC;
        double maxDeviceTempC = Double.NEGATIVE_INFINITY;
        double sumHumidity;
        double sumWindResistance;
        double maxWindResistance = Double.NEGATIVE_INFINITY;
        Map<Integer, Integer> payloadTypeCounts = new HashMap<>();

        void add(DroneSnapshot s) {
            count++;
            droneIds.add(s.sysid);
            sumDeviceTempC += s.payloadDeviceTempC;
            maxDeviceTempC = Math.max(maxDeviceTempC, s.payloadDeviceTempC);
            sumHumidity += s.payloadDeviceHumidity;
            sumWindResistance += s.payloadWindResistance;
            maxWindResistance = Math.max(maxWindResistance, s.payloadWindResistance);
            payloadTypeCounts.merge(s.payloadType, 1, Integer::sum);
        }

        String dominantPayloadType() {
            return payloadTypeCounts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(e -> payloadTypeName(e.getKey()))
                    .orElse(payloadTypeName(0));
        }
    }
}
