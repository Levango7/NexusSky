package io.aerofleet.cloud.commadapt;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 连接质量历史台账：按租户 × 日聚合连接质量采样，做幂等 upsert
 * 快照，覆盖 {@link LinkQualityMonitor} 仅内存存最新值、重启即失的
 * 缺口（账单级历史与计费读取）。
 *
 * <p>采样不触碰监控器热路径：每 5 分钟读取监控器当前最新机队质量，
 * 按 {@link DeviceRegistry#tenantOf(int)} 解析归属租户，逐日逐租户
 * 在内存累加；每日 03:15 对前一自然日做幂等 upsert 快照（错开 02:45
 * 的保留清理任务与 03:15 的计量台账快照——Boot 默认调度器单线程）。
 * 未归属（tenantId 为 null）的采样不进台账——计费只对真实租户。
 *
 * <p>连接质量分级（{@link #qualityLabel(double)}）：日均分 ≥80 良好、
 * 60–79 不稳定、&lt;60 断联，与监控器评分口径一致。
 */
@Component
public class LinkQualityLedgerService {

    private static final Logger log = LoggerFactory.getLogger(LinkQualityLedgerService.class);

    private final LinkQualityMonitor monitor;
    private final DeviceRegistry registry;
    private final LinkQualityLedgerRepository repo;

    /** 逐日逐租户的采样累加器：day → tenantId → 累加器。 */
    private final Map<LocalDate, Map<Integer, Acc>> acc = new ConcurrentHashMap<>();

    public LinkQualityLedgerService(LinkQualityMonitor monitor,
                                    DeviceRegistry registry,
                                    LinkQualityLedgerRepository repo) {
        this.monitor = monitor;
        this.registry = registry;
        this.repo = repo;
    }

    /** 定时采样入口：把监控器当前最新机队质量累积进当日聚合器。 */
    @Scheduled(fixedDelayString = "${aerofleet.comm-adapt.ledger-sample-interval-ms:300000}")
    public void sampleNow() {
        sampleDay(LocalDate.now(ZoneId.systemDefault()));
    }

    /** 对给定自然日累积一次采样（按租户）。 */
    public void sampleDay(LocalDate day) {
        for (CommQualityScore score : monitor.getFleetQuality()) {
            Integer tenant = tenantOf(score);
            if (tenant == null) {
                continue; // 未归属不进台账
            }
            acc.computeIfAbsent(day, k -> new ConcurrentHashMap<>())
                    .computeIfAbsent(tenant, k -> new Acc())
                    .add(score);
        }
    }

    /** 定时快照入口：对前一自然日做幂等 upsert。 */
    @Scheduled(cron = "0 15 3 * * *")
    public void snapshotYesterday() {
        snapshotDay(LocalDate.now(ZoneId.systemDefault()).minusDays(1));
    }

    /**
     * 对给定自然日做幂等快照：按租户聚合当日采样均值/等级分布/
     * 最优链路，已存在则更新、不存在则插入。返回落账的租户数。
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

            LinkQualityLedgerEntity row = repo.findByTenantIdAndPeriodDay(tenantId, day);
            boolean existed = row != null;
            if (row == null) {
                row = new LinkQualityLedgerEntity();
                row.setTenantId(tenantId);
                row.setPeriodDay(day);
            }
            row.setSampleCount(a.count);
            row.setAvgScore(round2(a.sumScore / a.count));
            row.setAvgRssiDbm(round2(a.sumRssi / a.count));
            row.setAvgLatencyMs(round2(a.sumLatency / a.count));
            row.setAvgPacketLossPct(round2(a.sumPacketLoss / a.count));
            row.setAvgJitterMs(round2(a.sumJitter / a.count));
            row.setAvgBandwidthKbps(round2(a.sumBandwidth / a.count));
            row.setGradeA(a.gradeA);
            row.setGradeB(a.gradeB);
            row.setGradeC(a.gradeC);
            row.setGradeD(a.gradeD);
            row.setGradeF(a.gradeF);
            row.setDominantBestLink(a.dominantBestLink());
            row.setQualityLabel(qualityLabel(row.getAvgScore()));
            row.setComputedAt(Instant.now().toEpochMilli());
            repo.save(row);
            written++;
            log.info("link quality ledger: tenant={} day={} samples={} avgScore={} label={} ({})",
                    tenantId, day, a.count, row.getAvgScore(), row.getQualityLabel(),
                    existed ? "upserted" : "inserted");
        }
        // 清理已落账的日（及更早），防累加器无界增长
        acc.keySet().removeIf(d -> !d.isAfter(day));
        return written;
    }

    /** 租户连接质量历史（按日升序）。 */
    public List<LinkQualityLedgerEntity> historyOf(Integer tenantId) {
        if (tenantId == null) {
            return repo.findAllByOrderByPeriodDayAscTenantIdAsc();
        }
        return repo.findByTenantIdOrderByPeriodDayAsc(tenantId);
    }

    /** 连接质量分级标签：日均分 ≥80 良好 / ≥60 不稳定 / 其余断联。 */
    static String qualityLabel(double avgScore) {
        if (avgScore >= 80) {
            return "良好";
        }
        if (avgScore >= 60) {
            return "不稳定";
        }
        return "断联";
    }

    private Integer tenantOf(CommQualityScore score) {
        Map<LinkQuality.LinkType, LinkQuality> details = score.getDetails();
        if (details == null || details.isEmpty()) {
            return null;
        }
        int sysid = details.values().iterator().next().getSysid();
        return registry.tenantOf(sysid);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** 单租户单日采样累加器。 */
    private static final class Acc {
        int count;
        double sumScore;
        double sumRssi;
        double sumLatency;
        double sumPacketLoss;
        double sumJitter;
        double sumBandwidth;
        int gradeA;
        int gradeB;
        int gradeC;
        int gradeD;
        int gradeF;
        Map<LinkQuality.LinkType, Integer> bestLinkCounts =
                new EnumMap<>(LinkQuality.LinkType.class);

        void add(CommQualityScore score) {
            count++;
            sumScore += score.getOverallScore();

            CommQualityScore.Grade g = score.getGrade();
            if (g != null) {
                switch (g) {
                    case A -> gradeA++;
                    case B -> gradeB++;
                    case C -> gradeC++;
                    case D -> gradeD++;
                    case F -> gradeF++;
                }
            }

            LinkQuality.LinkType best = score.getBestLinkType();
            if (best != null) {
                bestLinkCounts.merge(best, 1, Integer::sum);
            }
            LinkQuality lq = score.getDetails() != null
                    ? score.getDetails().get(best) : null;
            if (lq != null) {
                sumRssi += lq.getRssiDbm();
                sumLatency += lq.getLatencyMs();
                sumPacketLoss += lq.getPacketLossPct();
                sumJitter += lq.getJitterMs();
                sumBandwidth += lq.getBandwidthKbps();
            }
        }

        String dominantBestLink() {
            return bestLinkCounts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(e -> e.getKey().name())
                    .orElse(LinkQuality.LinkType.MESH.name());
        }
    }
}
