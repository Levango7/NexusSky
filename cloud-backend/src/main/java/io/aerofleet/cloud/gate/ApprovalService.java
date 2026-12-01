package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.audit.AuditService;
import io.aerofleet.cloud.security.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 自动命令审批服务（2026-12-01，用户决策 1A：全部需人工确认）。
 * <p>
 * <b>异步消费语义</b>（两次独立审查后的设计）：
 * <ol>
 *   <li>自动路径（无人值守调度）在**任何现场动作之前**调用 {@link AutoCommandGate#decide}；</li>
 *   <li>无可用批准 → 落 PENDING 申请单（QUEUED），本次运行直接结束（不开门、不上传、不 arm）；</li>
 *   <li>人工经 REST 批准 → 申请单变 APPROVED（<b>不在 HTTP 线程里执行任何命令</b>）；</li>
 *   <li>下一次调度周期：{@link #consumeApproved} 匹配到 APPROVED 且未执行的同键申请单 →
 *       门返回 ALLOWED（携带 approvalId），自动路径按**完整生命周期**执行
 *       （开门→上传→arm→起飞→监测→关门）；</li>
 *   <li>执行结果经 {@link #recordAttempt} 回写申请单（成功 executed=true；失败 → FAILED），
 *       失败后需重新批准才能再次自动执行。</li>
 * </ol>
 * 这样「批准」是授权令牌而非盲发命令：执行始终发生在编排的完整现场流程里，
 * 不会出现"只 arm 不监测/不关门"或"对已在飞行的飞机重启航线"。
 * <p>
 * 语义要点：去重（同键+同参数）、PENDING 上限（fail-closed）、TTL 过期、终态保留期、
 * 租户可见性；每个状态迁移写审计哈希链。
 */
@Component
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    /** 受审批管理的动作（有自动路径消费方，可按完整生命周期执行）。 */
    private static final Set<String> APPROVAL_MANAGED_ACTIONS = Set.of("ARM_START_MISSION");

    /** 审批结果码（Controller 映射 HTTP 状态）。 */
    public enum Code {
        /** 已批准（等待下一次调度周期消费执行）。 */
        APPROVED,
        /** 已拒绝。 */
        REJECTED,
        /** 申请不存在/对当前租户不可见。 */
        NOT_FOUND,
        /** 申请不在 PENDING（重复批准/已过期）。 */
        CONFLICT
    }

    /** 审批操作结果。 */
    public record Outcome(Code code, ApprovalRequest request) {
    }

    private final int ttlSeconds;
    private final int maxPending;
    private final int retentionSeconds;
    /** 批准后的消费窗口：cron 间隔可能很长，APPROVED 单在窗口内不会因保留期被清掉。 */
    private final int approvedTtlSeconds;
    private volatile AuditService auditService;
    private final AtomicLong idGenerator = new AtomicLong(1);
    private final ConcurrentHashMap<Long, ApprovalRequest> requests = new ConcurrentHashMap<>();

    public ApprovalService(
            @Value("${aerofleet.approval.ttl-seconds:300}") int ttlSeconds,
            @Value("${aerofleet.approval.max-pending:100}") int maxPending,
            @Value("${aerofleet.approval.retention-seconds:3600}") int retentionSeconds,
            @Value("${aerofleet.approval.approved-ttl-seconds:604800}") int approvedTtlSeconds) {
        this.ttlSeconds = Math.max(1, ttlSeconds);
        this.maxPending = Math.max(1, maxPending);
        this.retentionSeconds = Math.max(1, retentionSeconds);
        this.approvedTtlSeconds = Math.max(this.ttlSeconds, approvedTtlSeconds);
    }

    /** 审计服务（可空：纯单测不注入；缺失时审批照常工作、仅少审计记录）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAuditService(AuditService auditService) {
        this.auditService = auditService;
    }

    /** 该动作是否受审批管理（有消费方可按完整生命周期执行）。 */
    public boolean supports(String action) {
        return action != null && APPROVAL_MANAGED_ACTIONS.contains(action);
    }

    /**
     * 创建（或复用）一张 PENDING 申请单。
     * <p>
     * 去重键 = sysid + action + source + 租户 + <b>参数快照</b>（dockId/scheduleId 等）：
     * 不同 schedule 共用同一 sysid 时不会复用旧单，审批所见与将要执行的任务一致。
     *
     * @return 申请单；动作不支持或队列满时返回 null（调用方保持"拒绝"语义）
     */
    public synchronized ApprovalRequest submit(int sysid, String action, String source,
                                               Map<String, Object> params, Integer tenantId) {
        if (!supports(action)) {
            return null;
        }
        for (ApprovalRequest existing : requests.values()) {
            if (existing.getStatus() == ApprovalRequest.Status.PENDING
                    && sameKey(existing, sysid, action, source, params, tenantId)) {
                return existing;
            }
        }
        if (pendingCount(null) >= maxPending) {
            log.warn("审批队列已满（{}），拒绝新的自动命令申请 sysid={} action={} source={}",
                    maxPending, sysid, action, source);
            return null;
        }
        long now = System.currentTimeMillis();
        long id = idGenerator.getAndIncrement();
        ApprovalRequest request = new ApprovalRequest(id, sysid, action, source, params,
                tenantId, now, now + ttlSeconds * 1000L);
        requests.put(id, request);
        audit("system", "APPROVAL_REQUESTED", id,
                "sysid=" + sysid + " action=" + action + " source=" + source
                        + " tenant=" + tenantId + " params=" + params + " ttl=" + ttlSeconds + "s",
                null);
        log.info("自动命令申请已入队：approval={} sysid={} action={} source={} ttl={}s",
                id, sysid, action, source, ttlSeconds);
        return request;
    }

    /**
     * 消费一张已批准且未执行的申请单（由自动路径在完整生命周期开始前调用）。
     *
     * @return 匹配的 APPROVED 申请单；无可用批准时返回 null（调用方应走 submit/QUEUED）
     */
    public synchronized ApprovalRequest consumeApproved(int sysid, String action, String source,
                                                       Map<String, Object> params, Integer tenantId) {
        for (ApprovalRequest r : requests.values()) {
            if (r.getStatus() == ApprovalRequest.Status.APPROVED
                    && !r.isExecuted()
                    && sameKey(r, sysid, action, source, params, tenantId)) {
                return r;
            }
        }
        return null;
    }

    /**
     * 回写一次执行尝试的结果（由自动路径在 arm+startMission 被接受/失败时调用）。
     * <p>
     * 成功 → executed=true（仍 APPROVED）；失败 → FAILED + executionError，需重新批准。
     * 非 APPROVED 或已执行的申请单忽略（幂等）。
     */
    public void recordAttempt(long id, boolean success, String detail) {
        ApprovalRequest r = requests.get(id);
        if (r == null) {
            return;
        }
        synchronized (r) {
            if (r.getStatus() != ApprovalRequest.Status.APPROVED || r.isExecuted()) {
                return;
            }
            r.setExecuted(true);
            if (!success) {
                r.setStatus(ApprovalRequest.Status.FAILED);
                r.setExecutionError(detail);
            }
        }
        audit("system", success ? "APPROVAL_EXECUTED" : "APPROVAL_EXECUTION_FAILED", id,
                "sysid=" + r.getSysid() + " action=" + r.getAction() + " detail=" + detail, null);
    }

    /**
     * 查询申请单（按有效租户过滤）。
     */
    public List<ApprovalRequest> list(ApprovalRequest.Status statusFilter, Integer effectiveTenant) {
        List<ApprovalRequest> out = new ArrayList<>();
        for (ApprovalRequest r : requests.values()) {
            if (statusFilter != null && r.getStatus() != statusFilter) {
                continue;
            }
            if (visibleTo(r, effectiveTenant)) {
                out.add(r);
            }
        }
        out.sort(Comparator.comparingLong(ApprovalRequest::getId));
        return out;
    }

    /** 查询单张申请单（不可见返回 null）。 */
    public ApprovalRequest get(long id, Integer effectiveTenant) {
        ApprovalRequest r = requests.get(id);
        return r != null && visibleTo(r, effectiveTenant) ? r : null;
    }

    /**
     * 批准（仅标记 APPROVED；执行由下一次调度周期按完整生命周期完成）。
     *
     * @param id              申请单 ID
     * @param approver        批准人（JWT subject / API Key ID，已由 Controller 保证可解析）
     * @param reason          批准说明（可空）
     * @param ip              客户端 IP（审计）
     * @param effectiveTenant 有效租户
     */
    public Outcome approve(long id, String approver, String reason, String ip,
                           Integer effectiveTenant) {
        ApprovalRequest r = get(id, effectiveTenant);
        if (r == null) {
            return new Outcome(Code.NOT_FOUND, null);
        }
        synchronized (r) {
            if (r.getStatus() != ApprovalRequest.Status.PENDING) {
                return new Outcome(Code.CONFLICT, r);
            }
            long now = System.currentTimeMillis();
            if (now > r.getExpiresAt()) {
                // 过期扫描有间隔（默认 30s）：锁内复核，避免"已过期仍被批准"
                r.setStatus(ApprovalRequest.Status.EXPIRED);
                r.setDecidedAt(now);
                r.setDecisionReason("expired before approve");
                audit(approver, "APPROVAL_EXPIRED", id,
                        "sysid=" + r.getSysid() + " expired before approve", ip);
                return new Outcome(Code.CONFLICT, r);
            }
            r.setStatus(ApprovalRequest.Status.APPROVED);
            r.setDecidedBy(approver);
            r.setDecidedAt(now);
            r.setDecisionReason(reason);
            // 批准后的消费窗口独立于审批 TTL：等待下一次调度周期（cron 间隔可能很长）
            r.setExpiresAt(now + approvedTtlSeconds * 1000L);
        }
        audit(approver, "APPROVAL_APPROVED", id,
                "sysid=" + r.getSysid() + " action=" + r.getAction()
                        + " reason=" + reason, ip);
        log.info("自动命令申请已批准（等待下一次调度周期执行）：approval={} sysid={} by={}",
                id, r.getSysid(), approver);
        return new Outcome(Code.APPROVED, r);
    }

    /** 拒绝申请单。 */
    public Outcome reject(long id, String approver, String reason, String ip,
                          Integer effectiveTenant) {
        ApprovalRequest r = get(id, effectiveTenant);
        if (r == null) {
            return new Outcome(Code.NOT_FOUND, null);
        }
        synchronized (r) {
            if (r.getStatus() != ApprovalRequest.Status.PENDING) {
                return new Outcome(Code.CONFLICT, r);
            }
            r.setStatus(ApprovalRequest.Status.REJECTED);
            r.setDecidedBy(approver);
            r.setDecidedAt(System.currentTimeMillis());
            r.setDecisionReason(reason);
        }
        audit(approver, "APPROVAL_REJECTED", id,
                "sysid=" + r.getSysid() + " action=" + r.getAction()
                        + " reason=" + reason, ip);
        log.info("自动命令申请被拒绝：approval={} sysid={} action={} by={}",
                id, r.getSysid(), r.getAction(), approver);
        return new Outcome(Code.REJECTED, r);
    }

    /**
     * 后台清理：PENDING 超时 → EXPIRED；终态申请单超过保留期 → 移除。
     */
    @Scheduled(fixedDelayString = "${aerofleet.approval.cleanup-interval-ms:30000}")
    public void expirePending() {
        long now = System.currentTimeMillis();
        for (ApprovalRequest r : requests.values()) {
            boolean pendingExpired = r.getStatus() == ApprovalRequest.Status.PENDING
                    && now > r.getExpiresAt();
            boolean approvedExpired = r.getStatus() == ApprovalRequest.Status.APPROVED
                    && !r.isExecuted() && now > r.getExpiresAt();
            if (!pendingExpired && !approvedExpired) {
                continue;
            }
            synchronized (r) {
                if (r.getStatus() == ApprovalRequest.Status.PENDING && now > r.getExpiresAt()) {
                    r.setStatus(ApprovalRequest.Status.EXPIRED);
                    r.setDecidedAt(now);
                    r.setDecisionReason("expired after " + ttlSeconds + "s");
                } else if (r.getStatus() == ApprovalRequest.Status.APPROVED
                        && !r.isExecuted() && now > r.getExpiresAt()) {
                    // 批准了但一直没等到调度周期（或任务已不存在）：授权失效，需重新批准
                    r.setStatus(ApprovalRequest.Status.EXPIRED);
                    r.setDecidedAt(now);
                    r.setDecisionReason("approved but not consumed within "
                            + approvedTtlSeconds + "s");
                } else {
                    continue;
                }
            }
            audit("system", "APPROVAL_EXPIRED", r.getId(),
                    "sysid=" + r.getSysid() + " action=" + r.getAction()
                            + " status=" + r.getStatus() + " ttl=" + ttlSeconds
                            + "s approvedTtl=" + approvedTtlSeconds + "s", null);
        }
        long cutoff = now - retentionSeconds * 1000L;
        requests.entrySet().removeIf(e -> {
            ApprovalRequest r = e.getValue();
            if (r.getStatus() == ApprovalRequest.Status.PENDING) {
                return false;
            }
            // APPROVED 且未执行：保留到批准窗口到期（由上面的过期扫描负责），
            // 不能被 1h 保留期静默清掉（长 cron 间隔下批准会失效）。
            if (r.getStatus() == ApprovalRequest.Status.APPROVED && !r.isExecuted()) {
                return false;
            }
            long touched = r.getDecidedAt() > 0 ? r.getDecidedAt() : r.getCreatedAt();
            return touched < cutoff;
        });
    }

    /** 可见范围内 PENDING 数量（Controller 的 pending 计数用；null=全局管理员）。 */
    public int pendingCount(Integer effectiveTenant) {
        int n = 0;
        for (ApprovalRequest r : requests.values()) {
            if (r.getStatus() == ApprovalRequest.Status.PENDING && visibleTo(r, effectiveTenant)) {
                n++;
            }
        }
        return n;
    }

    /** 全部申请单数量（测试/诊断）。 */
    public int size() {
        return requests.size();
    }

    // =====================================================================
    // 内部
    // =====================================================================

    private static boolean sameKey(ApprovalRequest r, int sysid, String action, String source,
                                   Map<String, Object> params, Integer tenantId) {
        return r.getSysid() == sysid
                && r.getAction().equals(action)
                && Objects.equals(r.getSource(), source)
                && Objects.equals(r.getTenantId(), tenantId)
                && Objects.equals(r.getParams(), params == null ? Map.of() : params);
    }

    private boolean visibleTo(ApprovalRequest r, Integer effectiveTenant) {
        if (effectiveTenant == null) {
            return true; // 全局管理员
        }
        if (TenantContext.NO_ACCESS.equals(effectiveTenant)) {
            return false;
        }
        return effectiveTenant.equals(r.getTenantId());
    }

    private void audit(String user, String action, long id, String detail, String ip) {
        if (auditService == null) {
            return;
        }
        try {
            auditService.record(user, action, "approval:" + id, detail, ip);
        } catch (Exception e) {
            log.warn("审批审计写入失败 approval={}：{}", id, e.getMessage());
        }
    }
}
