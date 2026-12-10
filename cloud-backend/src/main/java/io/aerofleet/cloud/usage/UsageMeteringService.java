package io.aerofleet.cloud.usage;

import io.aerofleet.cloud.report.OperationsReportService;
import io.aerofleet.cloud.report.OperationsReportService.Sortie;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 持久化计量台账：按租户 × 日聚合 E6 报表的架次/时长/里程/能耗与
 * 缺陷数，做幂等 upsert 快照，覆盖运营报表 31 天内存窗口之外的
 * 历史（账单级审计与计费读取）。
 *
 * <p>聚合复用 {@link OperationsReportService}（架次分割 + 缺陷计数），
 * 不重复实现。每日 03:15 对前一自然日做快照（错开 02:45 的保留清理任务，
 * Boot 默认调度器单线程）。
 *
 * <p>未归属（tenantId 为 null）的用量不进台账——计费只对真实租户；
 * 报表视图仍可展示 unassigned，但账单不含。
 */
@Component
public class UsageMeteringService {

    private static final Logger log = LoggerFactory.getLogger(UsageMeteringService.class);

    private final OperationsReportService report;
    private final UsageMeteringRepository repo;

    public UsageMeteringService(OperationsReportService report,
                                 UsageMeteringRepository repo) {
        this.report = report;
        this.repo = repo;
    }

    /** 定时入口：对前一自然日做幂等快照。 */
    @Scheduled(cron = "0 15 3 * * *")
    public void snapshotYesterday() {
        snapshotDay(LocalDate.now(ZoneId.systemDefault()).minusDays(1));
    }

    /**
     * 对给定自然日做幂等快照：按租户聚合架次/时长/里程/能耗/缺陷数，
     * 已存在则更新、不存在则插入。返回落账的租户数。
     */
    public int snapshotDay(LocalDate day) {
        Instant from = day.atStartOfDay(ZoneId.systemDefault()).toInstant();
        Instant to = day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant();

        List<Sortie> sorties = report.sortiesOf(from, to);
        Map<String, Integer> defects = report.defectsByTenant(from, to);

        Map<Integer, List<Sortie>> byTenant = new LinkedHashMap<>();
        for (Sortie s : sorties) {
            if (s.tenantId() == null) {
                continue; // 未归属不进台账
            }
            byTenant.computeIfAbsent(s.tenantId(), k -> new ArrayList<>()).add(s);
        }

        int written = 0;
        for (Map.Entry<Integer, List<Sortie>> e : byTenant.entrySet()) {
            int tenantId = e.getKey();
            List<Sortie> tenantSorties = e.getValue();
            long flightSeconds = (long) tenantSorties.stream()
                    .mapToDouble(Sortie::minutes).sum() * 60;
            double distanceM = tenantSorties.stream()
                    .mapToDouble(Sortie::distanceKm).sum() * 1000.0;
            int batteryUsed = tenantSorties.stream()
                    .mapToInt(Sortie::batteryUsed).sum();
            int defectCount = defects.getOrDefault(
                    String.valueOf(tenantId), 0);

            UsageMeteringEntity row = repo.findByTenantIdAndPeriodDay(tenantId, day);
            boolean existed = row != null;
            if (row == null) {
                row = new UsageMeteringEntity();
                row.setTenantId(tenantId);
                row.setPeriodDay(day);
            }
            row.setSorties(tenantSorties.size());
            row.setFlightSeconds(flightSeconds);
            row.setDistanceM(Math.round(distanceM * 100) / 100.0);
            row.setBatteryUsedPct(batteryUsed);
            row.setDefects(defectCount);
            row.setComputedAt(Instant.now().toEpochMilli());
            repo.save(row);
            written++;
            log.info("usage metering: tenant={} day={} sorties={} defects={} ({})",
                    tenantId, day, tenantSorties.size(), defectCount,
                    existed ? "upserted" : "inserted");
        }
        return written;
    }

    /** 租户计量历史（按日升序）。 */
    public List<UsageMeteringEntity> historyOf(Integer tenantId) {
        if (tenantId == null) {
            return repo.findAllByOrderByPeriodDayAscTenantIdAsc();
        }
        return repo.findByTenantIdOrderByPeriodDayAsc(tenantId);
    }
}
