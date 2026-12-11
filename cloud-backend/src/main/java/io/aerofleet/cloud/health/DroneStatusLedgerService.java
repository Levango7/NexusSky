package io.aerofleet.cloud.health;

import io.aerofleet.cloud.gateway.DeviceRegistry;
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
 * 无人机状态历史台账：按租户 × 日聚合机队健康状态采样，
 * 做幂等 upsert 快照，覆盖 {@link HealthMonitorService} 仅
 * 内存缓存最新值与每机有界历史、重启即失的缺口
 * （账单级历史与计费读取）。
 *
 * <p>采样不触碰监控器热路径：每 5 分钟读取监控器当前最新
 * 机队评分，按 {@link DeviceRegistry#tenantOf(int)} 解析归属
 * 租户，逐日逐租户在内存累加；每日 03:20 对前一自然日做幂等
 * upsert 快照（错开 03:15 的计量台账与连接质量快照——Boot
 * 默认调度器单线程）。未归属（tenantId 为 null）的采样不进
 * 台账——计费只对真实租户。
 *
 * <p>无人机状态分级（{@link #statusLabel(double)}）：日均分
 * ≥80 良好、60–79 不良、&lt;60 无法工作，与计费维度
 * 「无人机状态（良好/不良/无法工作）」对应。
 */
@Component
public class DroneStatusLedgerService {

    private static final Logger log = LoggerFactory.getLogger(DroneStatusLedgerService.class);

    private final HealthMonitorService monitor;
    private final DeviceRegistry registry;
    private final DroneStatusLedgerRepository repo;

    /** 逐日逐租户的采样累加器：day → tenantId → 累加器。 */
    private final Map<LocalDate, Map<Integer, Acc>> acc = new ConcurrentHashMap<>();

    public DroneStatusLedgerService(HealthMonitorService monitor,
                                    DeviceRegistry registry,
                                    DroneStatusLedgerRepository repo) {
        this.monitor = monitor;
        this.registry = registry;
        this.repo = repo;
    }

    /** 定时采样入口：把监控器当前最新机队评分累积进当日聚合器。 */
    @Scheduled(fixedDelayString = "${aerofleet.health.ledger-sample-interval-ms:300000}")
    public void sampleNow() {
        sampleDay(LocalDate.now(ZoneId.systemDefault()));
    }

    /** 对给定自然日累积一次采样（按租户）。 */
    public void sampleDay(LocalDate day) {
        for (HealthScore score : monitor.getFleetScores()) {
            Integer tenant = registry.tenantOf(score.getSysid());
            if (tenant == null) {
                continue; // 未归属不进台账
            }
            acc.computeIfAbsent(day, k -> new ConcurrentHashMap<>())
                    .computeIfAbsent(tenant, k -> new Acc())
                    .add(score);
        }
    }

    /** 定时快照入口：对前一自然日做幂等 upsert。 */
    @Scheduled(cron = "0 20 3 * * *")
    public void snapshotYesterday() {
        snapshotDay(LocalDate.now(ZoneId.systemDefault()).minusDays(1));
    }

    /**
     * 对给定自然日做幂等快照：按租户聚合当日采样均值/等级分布/
     * 三分法状态计数/主导等级，已存在则更新、不存在则插入。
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

            DroneStatusLedgerEntity row = repo.findByTenantIdAndPeriodDay(tenantId, day);
            boolean existed = row != null;
            if (row == null) {
                row = new DroneStatusLedgerEntity();
                row.setTenantId(tenantId);
                row.setPeriodDay(day);
            }
            row.setSampleCount(a.count);
            row.setDroneCount(a.droneIds.size());
            row.setAvgScore(round2(a.sumScore / a.count));
            row.setGradeA(a.gradeA);
            row.setGradeB(a.gradeB);
            row.setGradeC(a.gradeC);
            row.setGradeD(a.gradeD);
            row.setGradeF(a.gradeF);
            row.setStatusHealthy(a.statusHealthy);
            row.setStatusWarning(a.statusWarning);
            row.setStatusCritical(a.statusCritical);
            row.setDominantGrade(a.dominantGrade());
            row.setStatusLabel(statusLabel(row.getAvgScore()));
            row.setComputedAt(Instant.now().toEpochMilli());
            repo.save(row);
            written++;
            log.info("drone status ledger: tenant={} day={} samples={} drones={} avgScore={} label={} ({})",
                    tenantId, day, a.count, a.droneIds.size(), row.getAvgScore(),
                    row.getStatusLabel(), existed ? "upserted" : "inserted");
        }
        // 清理已落账的日（及更早），防累加器无界增长
        acc.keySet().removeIf(d -> !d.isAfter(day));
        return written;
    }

    /** 租户无人机状态历史（按日升序）。 */
    public List<DroneStatusLedgerEntity> historyOf(Integer tenantId) {
        if (tenantId == null) {
            return repo.findAllByOrderByPeriodDayAscTenantIdAsc();
        }
        return repo.findByTenantIdOrderByPeriodDayAsc(tenantId);
    }

    /** 无人机状态分级标签：日均分 ≥80 良好 / ≥60 不良 / 其余无法工作。 */
    static String statusLabel(double avgScore) {
        if (avgScore >= 80) {
            return "良好";
        }
        if (avgScore >= 60) {
            return "不良";
        }
        return "无法工作";
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** 单租户单日采样累加器。 */
    private static final class Acc {
        int count;
        Set<Integer> droneIds = new HashSet<>();
        double sumScore;
        int gradeA;
        int gradeB;
        int gradeC;
        int gradeD;
        int gradeF;
        int statusHealthy;
        int statusWarning;
        int statusCritical;
        Map<HealthScore.Grade, Integer> gradeCounts =
                new EnumMap<>(HealthScore.Grade.class);

        void add(HealthScore score) {
            count++;
            droneIds.add(score.getSysid());
            sumScore += score.getOverallScore();

            HealthScore.Grade g = score.getGrade();
            if (g != null) {
                switch (g) {
                    case A -> gradeA++;
                    case B -> gradeB++;
                    case C -> gradeC++;
                    case D -> gradeD++;
                    case F -> gradeF++;
                }
                gradeCounts.merge(g, 1, Integer::sum);
            }

            int s = score.getOverallScore();
            if (s >= 80) {
                statusHealthy++;
            } else if (s >= 60) {
                statusWarning++;
            } else {
                statusCritical++;
            }
        }

        String dominantGrade() {
            return gradeCounts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(e -> e.getKey().name())
                    .orElse(HealthScore.Grade.A.name());
        }
    }
}
