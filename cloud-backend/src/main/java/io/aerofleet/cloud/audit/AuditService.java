package io.aerofleet.cloud.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import io.aerofleet.cloud.security.TenantContext;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 审计日志服务：记录和查询操作审计日志。
 * <p>
 * 双模式存储：
 * <ul>
 *   <li><b>内存缓冲</b>（始终维护）——{@link ConcurrentLinkedDeque}，默认保留最近 1000 条
 *       （{@code aerofleet.audit.capacity}），提供 DB 不可用时的查询回退；</li>
 *   <li><b>数据库持久化</b>（{@code aerofleet.audit.persist-to-db=true} 且
 *       Repository 可用时）——每条例记录同时写入 {@code audit_log} 表（V21），
 *       查询与计数走数据库。</li>
 * </ul>
 * <p>
 * <b>哈希链</b>：每条记录带 {@code prevHash}（上一条的 {@code entryHash}，首条为
 * 64 个 0）与 {@code entryHash} = SHA-256(prevHash + 时间戳毫秒 + 各字段)，
 * 两种模式都维护。{@link #verifyChain()} 重算全链定位首处断链——任何对历史
 * 记录内容的改动都会暴露。落库失败的行会推进内存链尾但不进库，下一次成功落库
 * 的行会因 prev_hash 指向前一条（未落库）哈希而被校验判为断链，使缺口可见。
 * <p>
 * 当 {@code aerofleet.audit.enabled=false} 时，{@link #record} 直接返回。
 * <p>
 * <b>保留策略</b>：{@code aerofleet.audit.retention-days}（默认 0=不删除）由
 * {@link AuditRetentionJob} 每日按时间删除链前缀的历史行；{@link #verifyChain()}
 * 读同一配置决定"链首不接创世哈希"是预期截断还是断链。
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    /** 默认内存日志上限，超出后丢弃最旧记录。 */
    private static final int DEFAULT_CAPACITY = 1000;

    /** 创世哈希：链首记录的 prevHash。 */
    static final String GENESIS_HASH = "0".repeat(64);

    /** 规范串字段分隔符（单元分隔符，避免字段拼接歧义）。 */
    private static final char SEP = '\u001F';

    private final boolean enabled;
    private final int capacity;
    private final ConcurrentLinkedDeque<AuditLog> logs = new ConcurrentLinkedDeque<>();

    /** 是否将审计日志持久化到数据库（默认 false，保持纯内存行为）。 */
    @Value("${aerofleet.audit.persist-to-db:false}")
    private boolean persistToDb;

    /**
     * 审计保留天数（与 {@link AuditRetentionJob} 读同一配置键）。
     * <p>
     * 只影响 {@link #verifyChain()} 的判定口径：{@code >0} 时链的前缀可能被保留策略
     * 删除，"链首 prev_hash 不是创世哈希"视为预期截断（结果里 {@code truncated=true}）；
     * {@code =0}（默认，未启用保留）时这种形态仍按断链判红，不降低防篡改强度。
     */
    @Value("${aerofleet.audit.retention-days:0}")
    private int retentionDays;

    /** JPA Repository（可选注入，数据库不可用时回退纯内存路径）。 */
    @Autowired(required = false)
    private AuditLogRepository auditLogRepository;

    /** 内存缓冲条数（避免 ConcurrentLinkedDeque.size() 的 O(n) 遍历）。 */
    private int memoryCount;

    /** 链尾哈希；null = 未初始化（首条写入时从库尾恢复，空库则取创世值）。 */
    private String lastHash;

    /** 链操作串行锁：哈希链必须按序生成，审计写入频率低，串行代价可接受。 */
    private final Object chainLock = new Object();

    public AuditService(@Value("${aerofleet.audit.enabled:true}") boolean enabled,
                        @Value("${aerofleet.audit.capacity:1000}") int capacity) {
        this.enabled = enabled;
        this.capacity = capacity > 0 ? capacity : DEFAULT_CAPACITY;
    }

    /**
     * 记录一条审计日志（内存 + 可选落库，维护哈希链）。
     *
     * @param userId 操作者标识
     * @param action HTTP 方法
     * @param target 请求路径
     * @param detail 操作详情（可为 null）
     * @param ip     客户端 IP
     */
    public void record(String userId, String action, String target, String detail, String ip) {
        if (!enabled) {
            return;
        }
        // 时间戳必须**先截断到毫秒**再拿去哈希、再落库 —— 两者必须是同一个值。
        //
        // 为什么：entry_hash 的规范串里用的是 ts.toEpochMilli()（毫秒），而落库的
        // Instant 若带着更高精度，数据库对 TIMESTAMP 列是**四舍五入**（H2 与 PostgreSQL
        // 都是），纳秒落在 [999999500, 999999999] 时会被进位到**下一毫秒**：
        //     写入 .639999500 → 读回 .640000
        // 于是 verifyChain() 从库里重算时 toEpochMilli() 与写入时差了 1，链被判为断链。
        // 概率约 1/2000 每条记录 —— 表现为"CI 偶发红一次"，极难定位。
        //
        // 截断到毫秒后：落库值本身就是毫秒精度，数据库再怎么四舍五入都不动它，
        // 读回重算必然一致。
        Instant ts = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        // 租户归属：取请求上下文的可写租户（NO_ACCESS 哨兵归 null，见 getWritableTenantId）。
        // 该字段**不进** entry_hash 规范串，加列不破坏历史哈希链（见 V52 说明）。
        Integer tenantId = TenantContext.getWritableTenantId();
        AuditLog entry;
        synchronized (chainLock) {
            String prevHash = currentChainHead();
            String entryHash = computeHash(prevHash, ts, userId, action, target, detail, ip);
            lastHash = entryHash;
            entry = new AuditLog(ts, userId, action, target, detail, ip, tenantId, prevHash, entryHash);

            logs.addLast(entry);
            // 超出容量时丢弃最旧记录
            while (memoryCount >= capacity && !logs.isEmpty()) {
                logs.pollFirst();
                memoryCount--;
            }
            memoryCount++;

            if (persistToDb && auditLogRepository != null) {
                try {
                    auditLogRepository.save(AuditLogEntity.from(entry, prevHash, entryHash));
                } catch (Exception e) {
                    // 内存链尾仍已推进：下一次成功落库的行会因 prev_hash 不匹配被 verifyChain 判为断链，缺口可见
                    log.warn("审计日志落库失败（本条仅存内存，链缺口将在 /api/v1/audit/verify 暴露）: {}", e.getMessage());
                }
            }
        }
        log.debug("审计日志: {}", entry);
    }

    /**
     * 查询全部审计日志（按时间倒序，最新的在前）。
     *
     * @return 不可修改的审计日志列表
     */
    public List<AuditLog> findAll() {
        if (persistToDb && auditLogRepository != null) {
            try {
                return auditLogRepository.findAllByOrderByIdDesc().stream()
                        .map(AuditLogEntity::toAuditLog)
                        .toList();
            } catch (Exception e) {
                log.warn("审计日志查询失败，回退内存缓冲: {}", e.getMessage());
            }
        }
        return memorySnapshot();
    }

    /**
     * 查询最近 N 条审计日志。
     *
     * @param limit 最大返回条数
     * @return 不可修改的审计日志列表
     */
    public List<AuditLog> findRecent(int limit) {
        if (persistToDb && auditLogRepository != null) {
            try {
                if (limit <= 0) {
                    return findAll();
                }
                return auditLogRepository.findAllByOrderByIdDesc(PageRequest.of(0, limit)).stream()
                        .map(AuditLogEntity::toAuditLog)
                        .toList();
            } catch (Exception e) {
                log.warn("审计日志查询失败，回退内存缓冲: {}", e.getMessage());
            }
        }
        List<AuditLog> all = memorySnapshot();
        if (limit <= 0 || limit >= all.size()) {
            return all;
        }
        return all.subList(0, limit);
    }

    /**
     * 查询某租户的最近 N 条审计日志（租户 ADMIN 的读取路径）。
     * <p>
     * 只返回 {@code tenant_id == tenantId} 的行；全局管理员操作的记录（tenant_id 为 null）
     * 不会出现在任何租户视图中。DB 不可用时回退到内存缓冲并按同一租户过滤。
     *
     * @param tenantId 租户 ID（非 null；调用方需先排除全局/无权限）
     * @param limit    最大返回条数
     * @return 不可修改的审计日志列表（最新在前）
     */
    public List<AuditLog> findRecentForTenant(Integer tenantId, int limit) {
        if (tenantId == null) {
            return List.of();
        }
        if (persistToDb && auditLogRepository != null) {
            try {
                int page = limit <= 0 ? Integer.MAX_VALUE : limit;
                return auditLogRepository
                        .findByTenantIdOrderByIdDesc(tenantId, PageRequest.of(0, page)).stream()
                        .map(AuditLogEntity::toAuditLog)
                        .toList();
            } catch (Exception e) {
                log.warn("审计日志租户查询失败，回退内存缓冲: {}", e.getMessage());
            }
        }
        List<AuditLog> mine = memorySnapshot().stream()
                .filter(a -> tenantId.equals(a.getTenantId()))
                .toList();
        if (limit <= 0 || limit >= mine.size()) {
            return mine;
        }
        return mine.subList(0, limit);
    }

    /**
     * 校验哈希链完整性，返回首个断链位置。
     * <p>
     * 数据库模式下从创世哈希起逐行重算（行按 id 升序）：内容被改 → entry_hash 不符；
     * 历史行缺失 → 后继行的 prev_hash 不符。<b>链首例外</b>：未启用审计保留时链首的
     * prev_hash 必须是创世哈希，否则判为断链（首行之前的记录不该存在又消失）；启用保留
     * （{@code retention-days>0}）时前缀行是预期被删的，链自现存首行起算，结果标
     * {@code truncated=true}。
     * <p>
     * 内存模式校验保留窗口内的链（容量裁剪必然使窗口首条之前没有记录，从窗口首条的
     * prev_hash 起算，同样以 {@code truncated} 标明前缀不可验）。
     *
     * @return 校验结果
     */
    public ChainVerification verifyChain() {
        if (persistToDb && auditLogRepository != null) {
            try {
                List<AuditLogEntity> rows = auditLogRepository.findAllByOrderByIdAsc();
                String prev = GENESIS_HASH;
                boolean truncated = false;
                int checked = 0;
                for (int i = 0; i < rows.size(); i++) {
                    AuditLogEntity r = rows.get(i);
                    if (i == 0 && !GENESIS_HASH.equals(r.getPrevHash())) {
                        if (retentionDays <= 0) {
                            return new ChainVerification(false, 0, r.getId(),
                                    "链首 prev_hash 不是创世哈希（首行之前的记录缺失；未启用审计保留，不按截断处理）", false);
                        }
                        truncated = true;
                        prev = r.getPrevHash();
                    }
                    if (!prev.equals(r.getPrevHash())) {
                        return new ChainVerification(false, checked, r.getId(),
                                "prev_hash 与前一条 entry_hash 不一致（历史行缺失或被改动）", truncated);
                    }
                    String expected = computeHash(prev, r.getTimestamp(), r.getUserId(),
                            r.getAction(), r.getTarget(), r.getDetail(), r.getIp());
                    if (!expected.equals(r.getEntryHash())) {
                        return new ChainVerification(false, checked, r.getId(),
                                "entry_hash 与记录内容不符（内容被改动）", truncated);
                    }
                    prev = r.getEntryHash();
                    checked++;
                }
                return new ChainVerification(true, checked, null, null, truncated);
            } catch (Exception e) {
                // 本分支与类内其余异常处理（findAll/findRecent/size/record）一致地告警。
                // 此前它不打日志，于是「库查询异常」与「记录真被篡改」对调用方是同一个
                // ok=false 判决：/api/v1/audit/verify 的运维读数会把一次基础设施抖动
                // 误读成安全事件，排查方向直接跑偏。日志是二者唯一的可区分信号，
                // 所以这里必须留，且带完整堆栈（debug 级）。
                log.warn("审计哈希链校验因查询异常中断，本轮结论无效（非篡改结论）: {}", e.toString(), e);
                return new ChainVerification(false, 0, null, "校验失败（查询异常）: " + e.getMessage(), false);
            }
        }

        List<AuditLog> mem;
        synchronized (chainLock) {
            mem = new ArrayList<>(logs);
        }
        boolean memTruncated = !mem.isEmpty() && !GENESIS_HASH.equals(mem.get(0).getPrevHash());
        String prev = mem.isEmpty() ? GENESIS_HASH : mem.get(0).getPrevHash();
        int checked = 0;
        for (AuditLog e : mem) {
            if (!prev.equals(e.getPrevHash())) {
                return new ChainVerification(false, checked, null, "第 " + (checked + 1) + " 条 prev_hash 不匹配", memTruncated);
            }
            String expected = computeHash(prev, e.getTimestamp(), e.getUserId(), e.getAction(),
                    e.getTarget(), e.getDetail(), e.getIp());
            if (!expected.equals(e.getEntryHash())) {
                return new ChainVerification(false, checked, null, "第 " + (checked + 1) + " 条 entry_hash 校验失败", memTruncated);
            }
            prev = e.getEntryHash();
            checked++;
        }
        return new ChainVerification(true, checked, null, null, memTruncated);
    }

    /**
     * 清空内存缓冲。
     * <p>
     * 只清内存窗口，不删除数据库中的历史行——落库的审计记录只能由
     * {@link AuditRetentionJob} 按保留策略删除（{@code retention-days} 默认 0，即不删）。
     */
    public void clear() {
        synchronized (chainLock) {
            logs.clear();
            memoryCount = 0;
        }
    }

    /**
     * 返回当前审计日志条数（数据库模式为库中总行数）。
     *
     * @return 日志条数
     */
    public int size() {
        if (persistToDb && auditLogRepository != null) {
            try {
                return (int) auditLogRepository.count();
            } catch (Exception e) {
                log.warn("审计日志计数失败，回退内存缓冲: {}", e.getMessage());
            }
        }
        synchronized (chainLock) {
            return memoryCount;
        }
    }

    /** 设置审计保留天数（主要用于测试注入；影响 verifyChain 对链首截断的判定口径）。 */
    void setRetentionDays(int retentionDays) {
        this.retentionDays = retentionDays;
    }

    /** 内存窗口快照（最新在前）。 */
    private List<AuditLog> memorySnapshot() {
        synchronized (chainLock) {
            List<AuditLog> snapshot = new ArrayList<>(logs);
            Collections.reverse(snapshot); // 最新的在前
            return Collections.unmodifiableList(snapshot);
        }
    }

    /** 链尾：首次调用时从库尾恢复（空库取创世值，库不可用按创世值继续并告警）。 */
    private String currentChainHead() {
        if (lastHash != null) {
            return lastHash;
        }
        if (persistToDb && auditLogRepository != null) {
            try {
                lastHash = auditLogRepository.findFirstByOrderByIdDesc()
                        .map(AuditLogEntity::getEntryHash)
                        .orElse(GENESIS_HASH);
                log.info("审计哈希链已恢复，链尾={}", lastHash);
                return lastHash;
            } catch (Exception e) {
                log.warn("审计链尾恢复失败，按创世哈希继续（可能产生链断裂告警）: {}", e.getMessage());
            }
        }
        lastHash = GENESIS_HASH;
        return lastHash;
    }

    /** SHA-256(prevHash + 时间戳毫秒 + 各字段)，UTF-8。 */
    private static String computeHash(String prevHash, Instant ts, String userId, String action,
                                      String target, String detail, String ip) {
        String canonical = prevHash + SEP
                + (ts == null ? "" : Long.toString(ts.toEpochMilli())) + SEP
                + nz(userId) + SEP + nz(action) + SEP + nz(target) + SEP + nz(detail) + SEP + nz(ip);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /**
     * 哈希链校验结果。
     *
     * @param ok          现存记录构成的链段是否自洽（{@code truncated=true} 时不含已删除的前缀）
     * @param checked     已通过校验的记录数
     * @param brokenAtId  首个断链记录的数据库 id（内存模式或无法定位时为 null）
     * @param reason      断链原因（完好时为 null）
     * @param truncated   链首之前是否还有已不存在的记录（前缀被保留策略删除 / 内存窗口被容量裁剪）
     */
    public record ChainVerification(boolean ok, int checked, Long brokenAtId, String reason, boolean truncated) {
    }
}
