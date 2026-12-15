package io.aerofleet.cloud.flightlog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 飞行日志保留清理：删除超过保留期的遥测行（DB 模式）与 JSONL 文件。
 * <p>
 * 两条存储路径都要裁：{@code persist-to-db=true} 时事件进 {@code flight_log} 表，
 * DB 写失败或 {@code false} 时进 {@code flight-logs/flight-YYYY-MM-DD.jsonl}——
 * 换过模式的部署会同时留着两套旧数据，所以文件与表各自按同一天数清理。
 * <p>
 * <b>DB 路径不再直接删</b>：先经 {@link FlightLogArchiveService} 落盘成 CSV.gz 并校验，
 * 校验通过才删本次归档范围内的行。归档关闭（{@code aerofleet.flightlog.archive.enabled=false}）
 * 时退回旧的直接删除；归档失败时<b>一行都不删</b>，宁可占空间也不丢证据。
 * <p>
 * 口径差异（有意为之）：DB 行按精确时刻裁剪（{@code now - N 天}），JSONL 按文件名
 * 日期<b>整天</b>删除（一天的事件全在同一文件里，无法部分删除）。因此当天写入
 * DB 失败回退到文件的事件，最迟在文件日期跨过后第 N 天被删。
 * <p>
 * {@code aerofleet.flightlog.retention-days<=0} 时整个任务空转（数据永久保留）。
 */
@Component
public class FlightLogRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(FlightLogRetentionJob.class);

    /** {@link FlightLogService} 的 JSONL 文件名格式；不认识的文件一律不动。 */
    private static final Pattern JSONL_FILE = Pattern.compile("^flight-(\\d{4}-\\d{2}-\\d{2})\\.jsonl$");

    private final Path dir;

    /** 保留天数；<=0 关闭清理。 */
    @Value("${aerofleet.flightlog.retention-days:30}")
    private int retentionDays = 30;

    /** 归档文件保留天数；<=0 永不清理。 */
    @Value("${aerofleet.flightlog.archive.retention-days:365}")
    private int archiveRetentionDays = 365;

    /** 可选注入：无 JPA 环境（纯 JSONL 部署）时只做文件清理。 */
    @Autowired(required = false)
    private FlightLogRepository repository;

    /** 可选注入：归档服务缺失时退回直接删除（保持旧部署行为）。 */
    @Autowired(required = false)
    private FlightLogArchiveService archiveService;

    /** 归档失败计数（按原因），供告警规则使用。 */
    @Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    public FlightLogRetentionJob(@Value("${aerofleet.flightlog.dir:./flight-logs}") String dir) {
        this.dir = Path.of(dir);
    }

    /**
     * 每天 03:30（本地时区）执行。与审计保留任务（03:45）错开 15 分钟：
     * 调度池配置为 {@code spring.task.scheduling.pool.size=8}（application.properties），
     * 59 个 @Scheduled 共用；错开是为了不与 1Hz 遥测推送争同一秒，而不是因为单线程。
     */
    @Scheduled(cron = "0 30 3 * * *")
    public void purgeOldEntries() {
        if (retentionDays <= 0) {
            return;
        }
        int rows = purgeDbArchived(Instant.now().minus(retentionDays, ChronoUnit.DAYS));
        int files = purgeFiles(LocalDate.now().minusDays(retentionDays));
        int archives = purgeArchives();
        if (rows > 0 || files > 0 || archives > 0) {
            log.info("飞行日志保留清理完成：数据库 {} 行、JSONL {} 个文件、过期归档 {} 份（保留 {} 天）",
                    rows, files, archives, retentionDays);
        }
    }

    /** 清理超过归档保留期的归档文件；归档服务缺失或保留天数<=0 时跳过。 */
    private int purgeArchives() {
        FlightLogArchiveService archive = this.archiveService;
        if (archive == null || archiveRetentionDays <= 0) {
            return 0;
        }
        try {
            return archive.purgeArchivesOlderThan(
                    Instant.now().minus(archiveRetentionDays, ChronoUnit.DAYS));
        } catch (Exception e) {
            log.warn("清理过期归档失败（不影响本轮其余清理）: {}", e.getMessage());
            return 0;
        }
    }

    /** DB 路径清理；repository 缺失（无 JPA）或失败时返回 0，不影响文件清理。 */
    private int purgeDb(Instant cutoff) {
        if (repository == null) {
            return 0;
        }
        try {
            return repository.deleteOlderThan(cutoff);
        } catch (Exception e) {
            log.warn("飞行日志 DB 保留清理失败（继续清理 JSONL 文件）: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 归档后再删。任何一步失败都返回 0（不删），失败原因记到
     * {@code aerofleet.flightlog.archive_errors{reason=...}}。
     */
    private int purgeDbArchived(Instant cutoff) {
        if (repository == null) {
            return 0;
        }
        FlightLogArchiveService archive = this.archiveService;
        if (archive == null || !archive.isEnabled()) {
            return purgeDb(cutoff);
        }
        FlightLogArchiveService.ArchiveResult result;
        try {
            var archived = archive.archiveBefore(cutoff);
            if (archived.isEmpty()) {
                return 0;
            }
            result = archived.get();
        } catch (Exception e) {
            countError("archive_failed");
            log.error("飞行日志冷归档失败，本轮不删除 DB 行（数据保留）: {}", e.getMessage());
            return 0;
        }

        try {
            // 核对 + 删除在同一 REPEATABLE READ 事务内完成（见 FlightLogRepository#purgeArchivedRange）：
            // 快照计数 == 归档行数才删，否则一行不删并记 rows_mismatch。
            // 只核对本次归档覆盖的范围（id <= maxId 且 timestamp < cutoff）：
            // 单轮归档有上限时，id 更大的积压行留给下一轮，不该被算成 mismatch。
            FlightLogRepository.PurgeOutcome outcome =
                    repository.purgeArchivedRange(result.maxId(), cutoff, result.rows());
            if (outcome.pending() != result.rows()) {
                // 归档文件里没有的行，宁可留下也不能删：可能是补采或并行写入。
                countError("rows_mismatch");
                log.error("飞行日志归档行数 {} 与库内同范围 {} 不一致，本轮不删除（见 {}）",
                        result.rows(), outcome.pending(), result.file());
                return 0;
            }
            int deleted = outcome.deleted();
            if (deleted != result.rows()) {
                // 删后核对：并发改写/删除导致实际删除数与文件行数不符时留痕告警。
                countError("delete_mismatch");
                log.error("飞行日志归档 {} 行但实际删除 {} 行（{}）",
                        result.rows(), deleted, result.file());
            }
            log.info("飞行日志冷归档后清理：归档 {} 行，删除 {} 行（{}）",
                    result.rows(), deleted, result.file());
            return deleted;
        } catch (Exception e) {
            countError("delete_failed");
            log.error("飞行日志归档成功但删除失败（数据保留，下轮重试）: {}", e.getMessage());
            return 0;
        }
    }

    private void countError(String reason) {
        io.micrometer.core.instrument.MeterRegistry registry = this.meterRegistry;
        if (registry != null) {
            registry.counter("aerofleet.flightlog.archive_errors", "reason", reason).increment();
        }
    }

    /** JSONL 路径清理：删除文件名日期早于 cutoff 的日志文件。 */
    private int purgeFiles(LocalDate cutoffDay) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream.toList();
        } catch (IOException e) {
            log.warn("飞行日志目录不可读，跳过文件清理: {} ({})", dir, e.getMessage());
            return 0;
        }
        int deleted = 0;
        for (Path f : files) {
            Matcher m = JSONL_FILE.matcher(f.getFileName().toString());
            if (!m.matches()) {
                continue;
            }
            LocalDate day;
            try {
                day = LocalDate.parse(m.group(1));
            } catch (DateTimeParseException e) {
                continue;
            }
            if (!day.isBefore(cutoffDay)) {
                continue;
            }
            // JSONL 兜底路径是 DB 写失败时唯一有数据的地方：删除前必须先归档
            // （gzip + 清单）。归档失败则保留原文件（fail-closed），并计错误指标。
            FlightLogArchiveService archive = this.archiveService;
            if (archive != null && archive.isEnabled()) {
                try {
                    archive.archiveJsonlFile(f);
                } catch (Exception e) {
                    countError("jsonl_archive_failed");
                    log.error("JSONL 兜底文件归档失败，本轮保留不删: {} ({})", f, e.getMessage());
                    continue;
                }
            }
            try {
                if (Files.deleteIfExists(f)) {
                    deleted++;
                }
            } catch (IOException e) {
                log.warn("删除过期飞行日志文件失败: {} ({})", f, e.getMessage());
            }
        }
        return deleted;
    }

    /** 设置保留天数（主要用于测试注入；<=0 关闭清理）。 */
    void setRetentionDays(int retentionDays) {
        this.retentionDays = retentionDays;
    }

    /** 当前保留天数（用于监控与测试断言）。 */
    int getRetentionDays() {
        return retentionDays;
    }
}
