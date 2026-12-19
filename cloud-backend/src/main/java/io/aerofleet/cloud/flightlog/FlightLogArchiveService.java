package io.aerofleet.cloud.flightlog;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;

/**
 * 飞行日志冷归档：把超过保留期的 {@code flight_log} 行导出成可回灌的 CSV.gz + 校验清单。
 * <p>
 * 为什么需要它：{@link FlightLogRetentionJob} 原来直接 {@code DELETE}，超过保留期的遥测
 * 就此永久消失——出事故要复盘三个月前的航迹时无数据可查。归档把"删除"改成
 * "先落盘、验过、再删"，存储成本从数据库页降到压缩文本。
 * <p>
 * 为什么是 CSV.gz 而不是仓库里现有的 JSONL：
 * <ul>
 *   <li>回灌走 PostgreSQL {@code COPY ... FROM STDIN WITH (FORMAT csv, HEADER true)}，
 *       千万行级只需一条命令，不需要逐行解析 JSON；</li>
 *   <li>gzip 解压即纯文本，{@code zcat | head} 就能人工核对，不依赖本服务。</li>
 * </ul>
 * <p>
 * <b>安全契约（fail-closed）</b>：本服务只负责"写文件 + 写清单 + 自校验"，不删任何行。
 * 删除由 {@link FlightLogRetentionJob} 在本方法成功返回后，用返回的 {@code maxId}
 * 与同一 cutoff 做范围删除——归档失败（磁盘满、权限、校验不一致）时一行都不会删。
 * <p>
 * 文件名带 UTC 时间戳，同一秒重复运行会失败而不是覆盖（{@code CREATE_NEW}）。
 * 写入先落到 {@code .part}，校验通过后再原子改名，进程中途崩溃不会留下"看起来完整"的坏文件。
 */
@Service
public class FlightLogArchiveService {

    private static final Logger log = LoggerFactory.getLogger(FlightLogArchiveService.class);

    /**
     * 归档列（与 {@link FlightLogEntity} 的列一一对应，含自增主键 id）。
     * 有测试用例断言它与实体列名保持一致，实体加字段时这里必须同步。
     */
    static final String[] COLUMNS = {
            "id", "timestamp", "type", "sysid", "lat", "lon", "relative_alt",
            "groundspeed", "battery", "voltage", "mode", "armed", "online",
            "severity", "text", "tenant_id", "task_id", "formation_id", "seq"
    };

    /** 清单格式版本；回灌脚本按它判断兼容性。 */
    static final String FORMAT = "flight-log-archive/1";

    /** JSONL 兜底归档清单格式版本。 */
    static final String JSONL_FORMAT = "flight-log-jsonl-archive/1";

    /** 归档文件命名中的 UTC 时间戳格式（与 FILE_STAMP 同口径）。 */
    private static final DateTimeFormatter ARCHIVE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    /**
     * 归档主体文件命名：csv.gz（DB 归档，带 UTC 时间戳）或 jsonl.gz（兜底文件归档，带日期）。
     * 只认这两个形态，目录里的其他文件一律不清理。
     */
    private static final java.util.regex.Pattern CSV_ARCHIVE_FILE =
            java.util.regex.Pattern.compile("^flight-log-archive-(\\d{8}T\\d{6}Z)(?:-\\d+)?\\.(csv\\.gz|manifest\\.json)$");

    private static final java.util.regex.Pattern JSONL_ARCHIVE_FILE =
            java.util.regex.Pattern.compile("^flight-log-jsonl-(\\d{4}-\\d{2}-\\d{2})(?:-\\d+)?\\.(jsonl\\.gz|manifest\\.json)$");

    /**
     * 归档查询。{@code ORDER BY id} 是必须的：id 即写入顺序，回灌时按原顺序重放；
     * 同时让调用方的"删 id<=maxId"与本次落盘范围严格对齐。
     */
    private static final String SELECT_SQL =
            "SELECT id, timestamp, type, sysid, lat, lon, relative_alt, groundspeed,"
                    + " battery, voltage, mode, armed, online, severity, text,"
                    + " tenant_id, task_id, formation_id, seq"
                    + " FROM flight_log WHERE timestamp < ? ORDER BY id";

    private static final DateTimeFormatter FILE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;

    private final DataSource dataSource;
    private final ObjectMapper mapper;
    private final Path archiveDir;
    private final boolean enabled;
    private final int fetchSize;
    private final long maxRows;
    private final MeterRegistry meterRegistry;

    public FlightLogArchiveService(
            DataSource dataSource,
            ObjectMapper mapper,
            // 归档目录：application.properties 里默认派生自 aerofleet.flightlog.dir（
            // ${aerofleet.flightlog.dir}/archive）。这里只读最终键、空值回落到同一派生默认——
            // 嵌套占位符 ${a:${b}/c} 会让 check-config-keys 的 @Value 扫描识别不到读者。
            @Value("${aerofleet.flightlog.archive.dir:}") String archiveDir,
            @Value("${aerofleet.flightlog.archive.enabled:true}") boolean enabled,
            @Value("${aerofleet.flightlog.archive.fetch-size:1000}") int fetchSize,
            @Value("${aerofleet.flightlog.archive.max-rows:0}") long maxRows,
            @Autowired(required = false) MeterRegistry meterRegistry) {
        this.dataSource = dataSource;
        this.mapper = mapper;
        this.archiveDir = (archiveDir == null || archiveDir.isBlank())
                ? Path.of("./flight-logs/archive")
                : Path.of(archiveDir);
        this.enabled = enabled;
        this.fetchSize = Math.max(1, fetchSize);
        this.maxRows = Math.max(0, maxRows);
        this.meterRegistry = meterRegistry;
    }

    /** 归档目录（供保留任务写入 JSONL 兜底归档与清理过期归档文件）。 */
    public Path getArchiveDir() {
        return archiveDir;
    }

    /**
     * 归档结果。{@code maxId} 是本次已落盘行里的最大 id——调用方只允许删除
     * {@code id <= maxId AND timestamp < cutoff}，保证"删的每一行都在文件里"。
     */
    public record ArchiveResult(Path file, Path manifest, long rows, long maxId,
                                Instant minTimestamp, Instant maxTimestamp, Instant cutoff) {
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 把 {@code timestamp < cutoff} 的全部行导出为一个 CSV.gz 并写清单。
     *
     * @return 没有可归档行时返回 {@link Optional#empty()}（不产生空文件）
     * @throws IOException 落盘/校验失败——调用方必须据此放弃删除
     */
    public Optional<ArchiveResult> archiveBefore(Instant cutoff) throws IOException {
        if (!enabled) {
            return Optional.empty();
        }
        Files.createDirectories(archiveDir);
        restrictDir(archiveDir);

        String base = uniqueBase();
        Path part = archiveDir.resolve(base + ".csv.gz.part");
        Path file = archiveDir.resolve(base + ".csv.gz");
        Path manifest = archiveDir.resolve(base + ".manifest.json");
        Path manifestPart = archiveDir.resolve(base + ".manifest.json.part");

        MessageDigest digest = sha256();
        Stats stats;
        try {
            stats = writeCsv(cutoff, part, digest);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(part);
            throw e;
        }

        if (stats.rows == 0) {
            Files.deleteIfExists(part);
            return Optional.empty();
        }

        String sha256 = HexFormat.of().formatHex(digest.digest());
        // 落盘后再读一遍算摘要：防"写到一半磁盘满/被截断"却号称为文件的现象。
        String recheck = sha256Of(part);
        if (!sha256.equals(recheck)) {
            Files.deleteIfExists(part);
            throw new IOException("归档文件校验失败：写入摘要 " + sha256 + "，回读摘要 " + recheck);
        }

        ArchiveResult result = new ArchiveResult(
                file, manifest, stats.rows, stats.maxId, stats.minTs, stats.maxTs, cutoff);
        // 先写清单临时文件，再依次原子改名 csv → manifest：
        // 任何一步失败都不会留下"有文件无清单"或"清单指向不存在文件"的半成品。
        createPrivateFile(manifestPart);
        writeManifestTo(manifestPart, result, sha256);
        try {
            Files.move(part, file, StandardCopyOption.ATOMIC_MOVE);
            try {
                Files.move(manifestPart, manifest, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.deleteIfExists(file);
                throw e;
            }
        } catch (IOException e) {
            Files.deleteIfExists(part);
            Files.deleteIfExists(manifestPart);
            throw e;
        }

        if (meterRegistry != null) {
            meterRegistry.counter("aerofleet.flightlog.archive_rows").increment(stats.rows);
        }
        log.info("飞行日志冷归档完成：{} 行（id {}-{}，时间 {} ~ {}）→ {}",
                stats.rows, stats.firstId, stats.maxId, stats.minTs, stats.maxTs, file);
        return Optional.of(result);
    }

    /**
     * 归档一份 JSONL 兜底文件（DB 写失败时唯一有数据的地方）：gzip + 清单后返回。
     * <p>
     * 调用方只在<b>本方法成功返回后</b>才删除原文件——归档失败抛异常，原文件保留。
     * 清单格式 {@code flight-log-jsonl-archive/1}：与 CSV 归档不同，JSONL 是逐行 JSON，
     * 回灌由人工/脚本按行解析，不承诺 SQL COPY 契约。
     *
     * @return 生成的 .jsonl.gz 路径
     * @throws IOException 落盘或校验失败
     */
    public Path archiveJsonlFile(Path source) throws IOException {
        Files.createDirectories(archiveDir);
        restrictDir(archiveDir);
        String day = source.getFileName().toString().replaceFirst("^flight-", "").replaceFirst("\\.jsonl$", "");
        String base = "flight-log-jsonl-" + day;
        int n = 1;
        while (Files.exists(archiveDir.resolve(base + ".jsonl.gz"))
                || Files.exists(archiveDir.resolve(base + ".manifest.json"))) {
            base = "flight-log-jsonl-" + day + "-" + n++;
        }
        Path file = archiveDir.resolve(base + ".jsonl.gz");
        Path manifest = archiveDir.resolve(base + ".manifest.json");
        Path manifestPart = archiveDir.resolve(base + ".manifest.json.part");
        Path part = archiveDir.resolve(base + ".jsonl.gz.part");

        MessageDigest digest = sha256();
        long rows = 0;
        createPrivateFile(part);
        try {
            try (InputStream in = Files.newInputStream(source);
                 OutputStream fos = Files.newOutputStream(part, StandardOpenOption.WRITE);
                 DigestOutputStream dos = new DigestOutputStream(
                         new BufferedOutputStream(fos, 1 << 16), digest);
                 GZIPOutputStream gz = new GZIPOutputStream(dos, 1 << 16)) {
                byte[] buf = new byte[1 << 16];
                int read;
                int last = -1;
                while ((read = in.read(buf)) > 0) {
                    gz.write(buf, 0, read);
                    for (int i = 0; i < read; i++) {
                        if (buf[i] == '\n') {
                            rows++;
                        }
                        last = buf[i];
                    }
                }
                if (last != -1 && last != '\n') {
                    rows++;
                }
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(part);
            throw e;
        }

        String sha256 = HexFormat.of().formatHex(digest.digest());
        String recheck = sha256Of(part);
        if (!sha256.equals(recheck)) {
            Files.deleteIfExists(part);
            throw new IOException("JSONL 归档校验失败：写入摘要 " + sha256 + "，回读摘要 " + recheck);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format", JSONL_FORMAT);
        m.put("file", file.getFileName().toString());
        m.put("source", source.getFileName().toString());
        m.put("rows", rows);
        m.put("sha256", sha256);
        m.put("archivedAt", ISO.format(Instant.now()));
        createPrivateFile(manifestPart);
        mapper.writerWithDefaultPrettyPrinter().writeValue(manifestPart.toFile(), m);

        try {
            Files.move(part, file, StandardCopyOption.ATOMIC_MOVE);
            try {
                Files.move(manifestPart, manifest, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.deleteIfExists(file);
                throw e;
            }
        } catch (IOException e) {
            Files.deleteIfExists(part);
            Files.deleteIfExists(manifestPart);
            throw e;
        }
        return file;
    }

    /**
     * 清理超过保留期的归档文件（csv.gz / jsonl.gz 与同名清单成对删除）。
     * 只删本服务命名规则内的文件，不认识的文件一律不动。
     *
     * @param cutoff 早于该时刻的归档被删除
     * @return 删除的归档主体文件数（不含 manifest）
     */
    public int purgeArchivesOlderThan(Instant cutoff) {
        if (!Files.isDirectory(archiveDir)) {
            return 0;
        }
        int deleted = 0;
        try (var stream = Files.list(archiveDir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                Instant archivedAt;
                boolean isBody;
                String baseName;
                java.util.regex.Matcher csv = CSV_ARCHIVE_FILE.matcher(name);
                java.util.regex.Matcher jsonl = JSONL_ARCHIVE_FILE.matcher(name);
                if (csv.matches()) {
                    try {
                        archivedAt = java.time.LocalDateTime.parse(csv.group(1), ARCHIVE_STAMP)
                                .toInstant(ZoneOffset.UTC);
                    } catch (java.time.format.DateTimeParseException e) {
                        continue;
                    }
                    isBody = csv.group(2).equals("csv.gz");
                    baseName = name.substring(0, name.length() - csv.group(2).length() - 1);
                } else if (jsonl.matches()) {
                    try {
                        archivedAt = java.time.LocalDate.parse(jsonl.group(1))
                                .atStartOfDay(ZoneOffset.UTC).toInstant();
                    } catch (java.time.format.DateTimeParseException e) {
                        continue;
                    }
                    isBody = jsonl.group(2).equals("jsonl.gz");
                    baseName = name.substring(0, name.length() - jsonl.group(2).length() - 1);
                } else {
                    continue;
                }
                if (!archivedAt.isBefore(cutoff)) {
                    continue;
                }
                if (isBody) {
                    // 先删主体，再删同名清单；主体删失败则保留清单避免半删
                    try {
                        if (Files.deleteIfExists(p)) {
                            deleted++;
                            Files.deleteIfExists(archiveDir.resolve(baseName + ".manifest.json"));
                        }
                    } catch (IOException e) {
                        log.warn("清理过期归档失败: {} ({})", p, e.getMessage());
                    }
                } else {
                    // 孤儿清单（主体已不在）：直接清掉
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException e) {
                        log.warn("清理过期归档清单失败: {} ({})", p, e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            log.warn("归档目录不可读，跳过归档清理: {} ({})", archiveDir, e.getMessage());
        }
        return deleted;
    }

    /**
     * 文件名基底，保证不覆盖已有归档。
     * <p>
     * 只用秒级时间戳不够：同一秒内跑两次（测试、手工重跑、补采后立即再跑）会撞名，
     * 而 {@code Files.move(..., ATOMIC_MOVE)} 对已存在目标是<b>静默替换</b>——
     * 第一份归档会无声消失。所以存在同名文件时追加 {@code -1}/{@code -2}。
     */
    private String uniqueBase() {
        String stamp = FILE_STAMP.format(Instant.now());
        String base = "flight-log-archive-" + stamp;
        int n = 1;
        while (Files.exists(archiveDir.resolve(base + ".csv.gz"))
                || Files.exists(archiveDir.resolve(base + ".csv.gz.part"))
                || Files.exists(archiveDir.resolve(base + ".manifest.json"))
                || Files.exists(archiveDir.resolve(base + ".manifest.json.part"))) {
            base = "flight-log-archive-" + stamp + "-" + n++;
        }
        return base;
    }

    private Stats writeCsv(Instant cutoff, Path target, MessageDigest digest) throws IOException {
        Stats stats = new Stats();
        // 单轮上限（maxRows>0）：首次归档面对历史积压时只导出至多 N 行，
        // 剩余行下一轮继续；maxRows<=0 保持不限量的旧行为。
        String sql = maxRows > 0 ? SELECT_SQL + " LIMIT ?" : SELECT_SQL;
        // 先以 0600 建文件再打开写入（CREATE_NEW 建出的文件权限是 0644，
        // 归档含全租户航迹与 text 字段，不能对同机其他用户可读）。
        createPrivateFile(target);
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            // PostgreSQL 只有在 autocommit=false 时才按 fetchSize 流式返回游标；
            // autocommit=true 会把整结果集拉进内存——千万行归档会直接把堆打爆。
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setFetchSize(fetchSize);
                ps.setTimestamp(1, Timestamp.from(cutoff));
                if (maxRows > 0) {
                    ps.setLong(2, maxRows);
                }
                try (ResultSet rs = ps.executeQuery();
                     OutputStream fos = Files.newOutputStream(target, StandardOpenOption.WRITE);
                     DigestOutputStream dos = new DigestOutputStream(
                             new BufferedOutputStream(fos, 1 << 16), digest);
                     GZIPOutputStream gz = new GZIPOutputStream(dos, 1 << 16);
                     Writer out = new OutputStreamWriter(gz, StandardCharsets.UTF_8)) {
                    CsvWriter csv = new CsvWriter(out);
                    csv.row(COLUMNS);
                    while (rs.next()) {
                        long id = rs.getLong(1);
                        Timestamp rawTs = rs.getTimestamp(2);
                        if (rawTs == null) {
                            // WHERE timestamp < ? 在 SQL 语义下不会选出 NULL（NULL 比较为 unknown），
                            // 真出现说明数据或谓词异常。这里只跳过并告警：若抛错，一行坏数据会让
                            // 归档永久失败、过期行永远删不掉（可用性风险）。该行不计入 stats，
                            // 也不会被 deleteArchived 的 timestamp < cutoff 谓词删掉——留在库里待人工处理。
                            log.warn("flight_log id={} 的 timestamp 为 NULL，跳过归档（该行不会被删除）", id);
                            continue;
                        }
                        Instant ts = rawTs.toInstant();
                        csv.row(new Object[]{
                                id,
                                ISO.format(ts),
                                rs.getString(3),
                                rs.getInt(4),
                                rs.getObject(5),
                                rs.getObject(6),
                                rs.getObject(7),
                                rs.getObject(8),
                                rs.getObject(9),
                                rs.getObject(10),
                                rs.getString(11),
                                rs.getObject(12),
                                rs.getObject(13),
                                rs.getObject(14),
                                rs.getString(15),
                                rs.getObject(16),
                                rs.getString(17),
                                rs.getString(18),
                                rs.getObject(19)
                        });
                        stats.accept(id, ts);
                    }
                }
            } finally {
                c.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IOException("读取 flight_log 失败: " + e.getMessage(), e);
        }
        return stats;
    }

    private void writeManifestTo(Path target, ArchiveResult r, String sha256) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format", FORMAT);
        m.put("file", r.file().getFileName().toString());
        m.put("rows", r.rows());
        m.put("maxId", r.maxId());
        m.put("cutoff", ISO.format(r.cutoff()));
        m.put("minTimestamp", ISO.format(r.minTimestamp()));
        m.put("maxTimestamp", ISO.format(r.maxTimestamp()));
        m.put("sha256", sha256);
        m.put("columns", COLUMNS);
        m.put("archivedAt", ISO.format(Instant.now()));
        mapper.writerWithDefaultPrettyPrinter().writeValue(target.toFile(), m);
    }

    private static String sha256Of(Path p) throws IOException {
        MessageDigest md = sha256();
        byte[] buf = new byte[1 << 16];
        try (InputStream in = Files.newInputStream(p)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /**
     * 归档目录权限收紧到 0700（仅属主可读写进入）。
     * <p>
     * 安全审计 F-08：归档里是<b>全租户</b>的航迹与 {@code text} 字段，默认 0755 意味着
     * 同机其他本地用户或误配的卷挂载都能直接读。尽力而为：非 POSIX 文件系统（Windows）
     * 或目录属主不是本进程（如 k8s 挂载卷由 root/fsGroup 创建）时忽略并留 debug 日志，
     * 不能因为权限加固失败而让归档任务整个停摆。
     */
    private static void restrictDir(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("归档目录权限未收紧（非 POSIX 或非属主）: {} ({})", dir, e.getMessage());
        }
    }

    /**
     * 以 0600 权限创建一个新文件（仅属主可读写）。非 POSIX 平台退化为普通建文件。
     *
     * @throws java.nio.file.FileAlreadyExistsException 目标已存在（不覆盖，fail-closed）
     */
    private static void createPrivateFile(Path p) throws IOException {
        try {
            Files.createFile(p, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            Files.createFile(p);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    /** 流式统计，避免为一行统计再遍历一次结果集。 */
    private static final class Stats {
        long rows;
        long firstId = -1;
        long maxId = -1;
        Instant minTs;
        Instant maxTs;

        void accept(long id, Instant ts) {
            if (rows == 0) {
                firstId = id;
                minTs = ts;
                maxTs = ts;
            }
            rows++;
            maxId = Math.max(maxId, id);
            if (ts.isBefore(minTs)) {
                minTs = ts;
            }
            if (ts.isAfter(maxTs)) {
                maxTs = ts;
            }
        }
    }

    /**
     * 最小 CSV 写出（RFC 4180）：含逗号/引号/换行的值加引号并转义引号；
     * {@code null} 写空字段（PostgreSQL COPY 里空字段= NULL，空串写成 {@code ""}）。
     */
    static final class CsvWriter {
        private final Writer out;

        CsvWriter(Writer out) {
            this.out = out;
        }

        void row(Object[] values) throws IOException {
            for (int i = 0; i < values.length; i++) {
                if (i > 0) {
                    out.write(',');
                }
                Object v = values[i];
                if (v == null) {
                    continue;
                }
                String s = v instanceof Instant ? ISO.format((Instant) v) : String.valueOf(v);
                if (s.isEmpty()) {
                    out.write("\"\"");
                } else if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0
                        || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
                    out.write('"');
                    out.write(s.replace("\"", "\"\""));
                    out.write('"');
                } else {
                    out.write(s);
                }
            }
            out.write('\n');
        }
    }
}
