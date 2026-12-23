package io.aerofleet.cloud.flightlog;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DuplicateKeyException;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link FlightLogService#replayPendingJsonl()} 单测：解析、幂等去重、检查点续写、失败停驻。
 * <p>
 * 用 mock 仓库替代真实数据库（与 FlightLogPersistenceTest 的 DB 路径互补），不启动 Spring 上下文。
 */
@DisplayName("飞行日志 JSONL 回补")
class FlightLogReplayTest {

    private static String line(String t, int sysid, Integer tenantId, Long seq) {
        return "{\"t\":\"" + t + "\",\"type\":\"telemetry\",\"sysid\":" + sysid
                + ",\"tenantId\":" + tenantId + ",\"seq\":" + seq + "}";
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = FlightLogService.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static FlightLogService service(Path dir, FlightLogRepository repo) throws Exception {
        FlightLogService s = new FlightLogService(dir.toString(), 1000L, new ObjectMapper());
        set(s, "replayEnabled", true);
        set(s, "persistToDb", true);
        set(s, "flightLogRepository", repo);
        return s;
    }

    @Test
    @DisplayName("补写全部行并写检查点，第二次不再重复")
    void replaysAndCheckpoints(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("flight-2026-12-20.jsonl");
        Files.writeString(f, line("2026-12-20T10:00:00", 1, 7, 1001L)
                + "\n" + line("2026-12-20T10:00:01", 2, 7, 1002L) + "\n", StandardCharsets.UTF_8);

        FlightLogRepository repo = mock(FlightLogRepository.class);
        when(repo.save(any(FlightLogEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        FlightLogService s = service(dir, repo);

        FlightLogService.ReplayResult r1 = s.replayPendingJsonl();
        assertThat(r1.ran()).isTrue();
        assertThat(r1.inserted()).isEqualTo(2);
        assertThat(r1.complete()).isTrue();
        verify(repo, times(2)).save(any(FlightLogEntity.class));

        // 检查点记录已处理 2 行
        Map<?, ?> state = new ObjectMapper().readValue(
                Files.readString(dir.resolve(".replay-state.json"), StandardCharsets.UTF_8), Map.class);
        assertThat(((Number) state.get("flight-2026-12-20.jsonl")).intValue()).isEqualTo(2);

        // 第二轮：无新增，不重复保存
        FlightLogService.ReplayResult r2 = s.replayPendingJsonl();
        assertThat(r2.inserted()).isZero();
        verify(repo, times(2)).save(any(FlightLogEntity.class));
    }

    @Test
    @DisplayName("唯一约束冲突视为已入库，不中断")
    void duplicateRowsAreSkipped(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("flight-2026-12-20.jsonl"),
                line("2026-12-20T10:00:00", 1, 7, 1001L) + "\n"
                        + line("2026-12-20T10:00:01", 2, 7, 1002L) + "\n", StandardCharsets.UTF_8);

        FlightLogRepository repo = mock(FlightLogRepository.class);
        AtomicInteger n = new AtomicInteger();
        when(repo.save(any(FlightLogEntity.class))).thenAnswer(inv -> {
            if (n.incrementAndGet() == 1) {
                throw new DuplicateKeyException("dup (tenant_id,sysid,seq)");
            }
            return inv.getArgument(0);
        });

        FlightLogService.ReplayResult r = service(dir, repo).replayPendingJsonl();
        assertThat(r.duplicates()).isEqualTo(1);
        assertThat(r.inserted()).isEqualTo(1);
        assertThat(r.complete()).isTrue();
    }

    @Test
    @DisplayName("数据库错误停在当前行之前，下一轮从该行续写")
    void dbErrorStopsAndResumes(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("flight-2026-12-20.jsonl"),
                line("2026-12-20T10:00:00", 1, 7, 1001L) + "\n"
                        + line("2026-12-20T10:00:01", 2, 7, 1002L) + "\n"
                        + line("2026-12-20T10:00:02", 3, 7, 1003L) + "\n", StandardCharsets.UTF_8);

        FlightLogRepository repo = mock(FlightLogRepository.class);
        AtomicInteger calls = new AtomicInteger();
        when(repo.save(any(FlightLogEntity.class))).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 2) {
                throw new IllegalStateException("connection reset");
            }
            return inv.getArgument(0);
        });

        FlightLogService s = service(dir, repo);
        FlightLogService.ReplayResult r1 = s.replayPendingJsonl();
        assertThat(r1.complete()).isFalse();
        assertThat(r1.failed()).isEqualTo(1);
        assertThat(r1.inserted()).isEqualTo(1);

        // 故障恢复后继续：从第 2 行补完剩余 2 行
        FlightLogRepository healthy = mock(FlightLogRepository.class);
        when(healthy.save(any(FlightLogEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        set(s, "flightLogRepository", healthy);

        FlightLogService.ReplayResult r2 = s.replayPendingJsonl();
        assertThat(r2.complete()).isTrue();
        assertThat(r2.inserted()).isEqualTo(2);
        verify(healthy, times(2)).save(any(FlightLogEntity.class));
    }

    @Test
    @DisplayName("半截行（写入线程正在追加）导致解析失败时回退，修正后补写")
    void truncatedLineIsRetried(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("flight-2026-12-20.jsonl");
        Files.writeString(f, line("2026-12-20T10:00:00", 1, 7, 1001L) + "\n{\"t\":\"2026-",
                StandardCharsets.UTF_8);

        FlightLogRepository repo = mock(FlightLogRepository.class);
        when(repo.save(any(FlightLogEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        FlightLogService s = service(dir, repo);

        FlightLogService.ReplayResult r1 = s.replayPendingJsonl();
        assertThat(r1.inserted()).isEqualTo(1);
        assertThat(r1.complete()).isFalse();

        // 该行补全后，下一轮从断点续写
        Files.writeString(f, line("2026-12-20T10:00:00", 1, 7, 1001L) + "\n"
                + line("2026-12-20T10:00:01", 2, 7, 1002L) + "\n", StandardCharsets.UTF_8);
        FlightLogService.ReplayResult r2 = s.replayPendingJsonl();
        assertThat(r2.complete()).isTrue();
        assertThat(r2.inserted()).isEqualTo(1);
    }

    @Test
    @DisplayName("persist-to-db 关闭时不回补")
    void skippedWhenPersistDisabled(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("flight-2026-12-20.jsonl"),
                line("2026-12-20T10:00:00", 1, 7, 1001L) + "\n", StandardCharsets.UTF_8);
        FlightLogRepository repo = mock(FlightLogRepository.class);
        FlightLogService s = new FlightLogService(dir.toString(), 1000L, new ObjectMapper());
        set(s, "replayEnabled", true);
        set(s, "persistToDb", false);
        set(s, "flightLogRepository", repo);

        FlightLogService.ReplayResult r = s.replayPendingJsonl();
        assertThat(r.ran()).isFalse();
        assertThat(r.reason()).isEqualTo("persist-disabled");
        verify(repo, never()).save(any());
    }
}
