package io.aerofleet.cloud.flightlog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 冷归档集成测试（{@code @SpringBootTest} + H2）。
 * <p>
 * 重点不是"文件写出来了"，而是三条安全不变量：
 * <ol>
 *   <li>只归档 {@code timestamp < cutoff} 的行，边界行不归档也不删；</li>
 *   <li>归档失败（目录不可写等）时保留任务一行都不删——fail-closed；</li>
 *   <li>删除只按归档返回的 {@code id <= maxId} 范围，归档之后才补进来的旧时间戳行
 *       （id 更大）不会被误删。</li>
 * </ol>
 * {@code fetch-size=2} 是故意的：强制多批游标读取，覆盖分批路径。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:flightlog-archive-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "aerofleet.flightlog.persist-to-db=true",
        "aerofleet.flightlog.dir=./flight-logs-archive-test",
        "aerofleet.flightlog.archive.dir=./flight-logs-archive-test/archive",
        "aerofleet.flightlog.archive.fetch-size=2",
        "aerofleet.flightlog.retention-days=30",
        "aerofleet.flightlog.track-interval-ms=0",
        "aerofleet.device-registry.persist=false",
        "spring.cache.type=none",
        "aerofleet.udp-port=0",
        "aerofleet.drone-port=14559",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
})
@DisplayName("FlightLog 冷归档")
class FlightLogArchiveTest {

    private static final Path DIR = Path.of("./flight-logs-archive-test");
    private static final Path ARCHIVE = DIR.resolve("archive");

    @Autowired
    private FlightLogRepository repository;

    @Autowired
    private FlightLogArchiveService archiveService;

    @Autowired
    private FlightLogRetentionJob retentionJob;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() throws IOException {
        repository.deleteAll();
        FlightLogRetentionTest.deleteTree(DIR);
        Files.createDirectories(ARCHIVE);
        retentionJob.setRetentionDays(30);
    }

    @AfterEach
    void tearDown() throws IOException {
        FlightLogRetentionTest.deleteTree(DIR);
    }

    // ===== 归档内容 =====

    @Test
    @DisplayName("只归档 cutoff 之前的行：清单行数/时间范围/摘要与文件一致")
    void archivesOnlyRowsBeforeCutoff() throws IOException {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant old = now.minus(45, ChronoUnit.DAYS);
        save(1, old, 10.0, "old-a");
        save(1, old.plusSeconds(1), 20.0, "old,b\"quote");
        save(1, old.plusSeconds(2), 30.0, "old-c");
        save(1, now.minus(1, ChronoUnit.HOURS), 40.0, "fresh");

        Instant cutoff = now.minus(30, ChronoUnit.DAYS);
        Optional<FlightLogArchiveService.ArchiveResult> archived = archiveService.archiveBefore(cutoff);

        assertThat(archived).isPresent();
        assertThat(archived.get().rows()).isEqualTo(3);
        assertThat(archived.get().minTimestamp()).isEqualTo(old);
        assertThat(archived.get().maxTimestamp()).isEqualTo(old.plusSeconds(2));
        assertThat(Files.exists(archived.get().file())).isTrue();
        assertThat(Files.exists(archived.get().manifest())).isTrue();
        // 没有 .part 残留
        try (var s = Files.list(ARCHIVE)) {
            assertThat(s.map(p -> p.getFileName().toString()))
                    .noneMatch(n -> n.endsWith(".part"));
        }

        List<String> lines = gzLines(archived.get().file());
        assertThat(lines).hasSize(4); // 表头 + 3 行
        assertThat(lines.get(0).split(",")).hasSize(FlightLogArchiveService.COLUMNS.length);
        assertThat(String.join("\n", lines)).contains("old-a");

        JsonNode manifest = mapper.readTree(archived.get().manifest().toFile());
        assertThat(manifest.path("format").asText()).isEqualTo(FlightLogArchiveService.FORMAT);
        assertThat(manifest.path("rows").asLong()).isEqualTo(3);
        assertThat(manifest.path("file").asText())
                .isEqualTo(archived.get().file().getFileName().toString());
        assertThat(manifest.path("sha256").asText()).hasSize(64);
        assertThat(manifest.path("columns")).hasSize(FlightLogArchiveService.COLUMNS.length);
    }

    @Test
    @DisplayName("CSV 转义：逗号/引号/换行按 RFC 4180 加引号")
    void csvEscapesSpecialCharacters() throws IOException {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        FlightLogEntity e = base(now.minus(45, ChronoUnit.DAYS), 10.0);
        e.setText("a,b\"c\nd");
        repository.save(e);

        Optional<FlightLogArchiveService.ArchiveResult> archived =
                archiveService.archiveBefore(now.minus(30, ChronoUnit.DAYS));

        assertThat(archived).isPresent();
        String raw = gzRaw(archived.get().file());
        assertThat(raw).contains("\"a,b\"\"c\nd\"");
    }

    @Test
    @DisplayName("CSV：null 写空字段、空串写 \"\"，列数恒为 19")
    void csvDistinguishesNullFromEmptyString() throws IOException {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        FlightLogEntity e = base(now.minus(45, ChronoUnit.DAYS), 10.0);
        e.setText("plain");
        e.setTaskId(null);
        e.setFormationId("");
        repository.save(e);

        Optional<FlightLogArchiveService.ArchiveResult> archived =
                archiveService.archiveBefore(now.minus(30, ChronoUnit.DAYS));

        assertThat(archived).isPresent();
        List<String> lines = gzLines(archived.get().file());
        String[] row = lines.get(1).split(",", -1);
        assertThat(row).hasSize(19);
        assertThat(row[16]).isEmpty();          // task_id = NULL → 空字段
        assertThat(row[17]).isEqualTo("\"\"");  // formation_id = "" → 空串
    }

    @Test
    @DisplayName("没有过期行：返回空，不产生文件")
    void nothingToArchiveLeavesNoFile() throws IOException {
        save(1, Instant.now().minus(1, ChronoUnit.HOURS), 10.0, "fresh");

        Optional<FlightLogArchiveService.ArchiveResult> archived =
                archiveService.archiveBefore(Instant.now().minus(30, ChronoUnit.DAYS));

        assertThat(archived).isEmpty();
        try (var s = Files.list(ARCHIVE)) {
            assertThat(s.count()).isZero();
        }
        assertThat(repository.count()).isEqualTo(1);
    }

    // ===== 删除契约 =====

    @Test
    @DisplayName("清理任务：先归档再删，只删归档范围内的行")
    void retentionArchivesThenDeletes() throws IOException {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        save(1, now.minus(45, ChronoUnit.DAYS), 10.0, "old-1");
        save(1, now.minus(40, ChronoUnit.DAYS), 20.0, "old-2");
        save(1, now.minus(1, ChronoUnit.HOURS), 30.0, "fresh");

        retentionJob.purgeOldEntries();

        assertThat(repository.findByTypeAndSysid("telemetry", 1))
                .hasSize(1)
                .allMatch(e -> "fresh".equals(e.getText()));

        List<Path> archives = listArchives();
        assertThat(archives).hasSize(1);
        assertThat(gzLines(archives.get(0))).hasSize(3); // 表头 + 2 行

        // 幂等：再跑一次不产生第二个归档文件
        retentionJob.purgeOldEntries();
        assertThat(listArchives()).hasSize(1);
    }

    @Test
    @DisplayName("fail-closed：归档目录不可用时不删任何行")
    void archiveFailureKeepsAllRows() throws IOException {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        save(1, now.minus(45, ChronoUnit.DAYS), 10.0, "old");

        // 归档目录指向一个普通文件 → createDirectories 失败 → 必须放弃删除
        Path blocker = DIR.resolve("blocker");
        Files.writeString(blocker, "not a dir", StandardCharsets.UTF_8);
        FlightLogArchiveService broken = new FlightLogArchiveService(
                dataSource, mapper, blocker.toString(), true, 2, null);
        ReflectionTestUtils.setField(retentionJob, "archiveService", broken);
        try {
            retentionJob.purgeOldEntries();
        } finally {
            ReflectionTestUtils.setField(retentionJob, "archiveService", archiveService);
        }

        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("归档之后写入的旧时间戳行（id 更大）不被误删，下一轮才归档")
    void lateOldRowSurvivesIdRangeDelete() throws IOException {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        save(1, now.minus(45, ChronoUnit.DAYS), 10.0, "first");

        retentionJob.purgeOldEntries();
        assertThat(repository.count()).isZero();

        // 模拟补采：时间戳很旧，但 id 更大
        save(1, now.minus(50, ChronoUnit.DAYS), 99.0, "late-backfill");
        long lateId = repository.findByTypeAndSysid("telemetry", 1).get(0).getId();

        retentionJob.purgeOldEntries();

        // 第二轮把它归档并删除，且出现在第二个归档文件里
        assertThat(repository.count()).isZero();
        List<Path> archives = listArchives();
        assertThat(archives).hasSize(2);
        String all = archives.stream().map(p -> {
            try {
                return String.join("\n", gzLines(p));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }).reduce("", (a, b) -> a + "\n" + b);
        assertThat(all).contains("late-backfill");
        assertThat(lateId).isPositive();
    }

    @Test
    @DisplayName("归档列与 FlightLogEntity 的插入列一致（实体加字段必须同步这里）")
    void columnsMatchEntity() {
        String[] entityColumns = FlightLogEntity.insertColumnNames();
        assertThat(FlightLogArchiveService.COLUMNS)
                .hasSize(entityColumns.length + 1)
                .containsExactly(concat("id", entityColumns));
    }

    // ===== 辅助 =====

    private static String[] concat(String head, String[] tail) {
        String[] all = new String[tail.length + 1];
        all[0] = head;
        System.arraycopy(tail, 0, all, 1, tail.length);
        return all;
    }

    private FlightLogEntity base(Instant ts, double alt) {
        FlightLogEntity e = new FlightLogEntity();
        e.setTimestamp(ts);
        e.setType("telemetry");
        e.setSysid(1);
        e.setLat(39.9);
        e.setLon(116.4);
        e.setRelativeAlt(alt);
        return e;
    }

    private void save(int sysid, Instant ts, double alt, String text) {
        FlightLogEntity e = base(ts, alt);
        e.setSysid(sysid);
        e.setText(text);
        repository.save(e);
    }

    private List<Path> listArchives() throws IOException {
        try (var s = Files.list(ARCHIVE)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".csv.gz")).toList();
        }
    }

    private static List<String> gzLines(Path file) throws IOException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file));
             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return r.lines().toList();
        }
    }

    private static String gzRaw(Path file) throws IOException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
