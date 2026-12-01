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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 自动命令审批服务（2026-12-01，用户决策 1A：全部需人工确认）。
 * <p>
 * 职责：自动路径的危险动作被 {@link AutoCommandGate} 拦截时，落一张 PENDING 申请单；
 * 人工经 REST 批准后由 {@link ApprovedCommandExecutor} 执行，拒绝/超时则终止。
 * 每个状态迁移都写审计哈希链（谁、何时、批/拒了什么、执行结果）。
 * <p>
 * 语义要点：
 * <ul>
 *   <li><b>去重</b>：同 sysid+action+source+租户 已有 PENDING 时复用，避免调度循环刷屏；</li>
 *   <li><b>有界</b>：PENDING 超上限（默认 100）时新请求被拒（门侧回 DENIED，不静默丢弃）；</li>
 *   <li><b>TTL</b>：默认 300s 未处理自动 EXPIRED（后台清理），防止陈旧申请被误批；</li>
 *   <li><b>租户</b>：申请单携带提交方租户；列表/审批按有效租户过滤，非管理员看不到
 *       其他租户的申请（null 租户仅全局管理员可见）——与设备注册表可见性同口径。</li>
 * </ul>
 */
@Component
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    /** 审批结果码（Controller 映射 HTTP 状态）。 */
    public enum Code {
        /** 已批准且执行成功。 */
        APPROVED_EXECUTED,
        /** 已批准但执行失败（命令被拒/无 ACK）。 */
        APPROVED_EXECUTION_FAILED,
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

    private final ApprovedCommandExecutor executor;
    private volatile AuditService auditService;
    private final int ttlSeconds;
    private final int maxPending;
    /** 终态申请单保留期（秒）：超期清理，防止 requests 无限增长。 */
    private final int retentionSeconds;
    private final AtomicLong idGenerator = new AtomicLong(1);
    private final ConcurrentHashMap<Long, ApprovalRequest> requests = new ConcurrentHashMap<>();

    public ApprovalService(ApprovedCommandExecutor executor,
                           @Value("${aerofleet.approval.ttl-seconds:300}") int ttlSeconds,
                           @Value("${aerofleet.approval.max-pending:100}") int maxPending,
                           @Value("${aerofleet.approval.retention-seconds:3600}") int retentionSeconds) {
        this.executor = executor;
        this.ttlSeconds = Math.max(1, ttlSeconds);
        this.maxPending = Math.max(1, maxPending);
        this.retentionSeconds = Math.max(1, retentionSeconds);
    }

    /** 审计服务（可空：纯单测不注入；缺失时审批照常工作、仅少审计记录）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAuditService(AuditService auditService) {
        this.auditService = auditService;
    }

    /** 该动作是否有可审批的执行实现。 */
    public boolean supports(String action) {
        return executor.supports(action);
    }

    /**
     * 创建（或复用）一张 PENDING 申请单。
     *
     * @return 申请单；动作不支持或队列满时返回 null（调用方保持"拒绝"语义）
     */
    public ApprovalRequest submit(int sysid, String action, String source,
                                  Map<String, Object> params, Integer tenantId) {
        if (!supports(action)) {
            return null;
        }
        // 去重：同目标 + 同动作 + 同来源 + 同租户 已有 PENDING 则复用
        for (ApprovalRequest existing : requests.values()) {
            if (existing.getStatus() == ApprovalRequest.Status.PENDING
                    && existing.getSysid() == sysid
                    && existing.getAction().equals(action)
                    && Objects.equals(existing.getSource(), source)
                    && Objects.equals(existing.getTenantId(), tenantId)) {
                return existing;
            }
        }
        if (pendingCount() >= maxPending) {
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
                        + " tenant=" + tenantId + " ttl=" + ttlSeconds + "s", null);
        log.info("自动命令申请已入队：approval={} sysid={} action={} source={} ttl={}s",
                id, sysid, action, source, ttlSeconds);
        return request;
    }

    /**
     * 查询申请单（按有效租户过滤）。
     *
     * @param statusFilter 可选状态过滤；null=全部
     * @param effectiveTenant 有效租户（null=全局管理员；{@link TenantContext#NO_ACCESS}=无权）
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
     * 批准并执行申请单。
     *
     * @param id              申请单 ID
     * @param approver        批准人（JWT subject）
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
            r.setStatus(ApprovalRequest.Status.APPROVED);
            r.setDecidedBy(approver);
            r.setDecidedAt(System.currentTimeMillis());
            r.setDecisionReason(reason);
        }
        audit(approver, "APPROVAL_APPROVED", id,
                "sysid=" + r.getSysid() + " action=" + r.getAction()
                        + " reason=" + reason, ip);
        try {
            String detail = executor.execute(r);
            r.setExecuted(true);
            r.setExecutionError(null);
            audit(approver, "APPROVAL_EXECUTED", id, detail, ip);
            return new Outcome(Code.APPROVED_EXECUTED, r);
        } catch (Exception e) {
            // 已批准但执行失败：状态 FAILED，不假成功
            r.setStatus(ApprovalRequest.Status.FAILED);
            r.setExecutionError(e.getMessage());
            audit(approver, "APPROVAL_EXECUTION_FAILED", id,
                    "sysid=" + r.getSysid() + " error=" + e.getMessage(), ip);
            log.warn("已批准自动命令执行失败：approval={} sysid={} error={}",
                    id, r.getSysid(), e.getMessage());
            return new Outcome(Code.APPROVED_EXECUTION_FAILED, r);
        }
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
     * 后台清理：PENDING 超时 → EXPIRED；终态申请单超过保留期 → 移除（默认每 30s 一次，可配）。
     * <p>
     * 审计哈希链保留历史，内存态申请单只需覆盖「近期可查」窗口——否则 requests
     * 会随运行时长无限增长（安全审查项：有界资源）。
     */
    @Scheduled(fixedDelayString = "${aerofleet.approval.cleanup-interval-ms:30000}")
    public void expirePending() {
        long now = System.currentTimeMillis();
        for (ApprovalRequest r : requests.values()) {
            if (r.getStatus() != ApprovalRequest.Status.PENDING) {
                continue;
            }
            synchronized (r) {
                if (r.getStatus() == ApprovalRequest.Status.PENDING && now > r.getExpiresAt()) {
                    r.setStatus(ApprovalRequest.Status.EXPIRED);
                    r.setDecidedAt(now);
                    r.setDecisionReason("expired after " + ttlSeconds + "s");
                } else {
                    continue;
                }
            }
            audit("system", "APPROVAL_EXPIRED", r.getId(),
                    "sysid=" + r.getSysid() + " action=" + r.getAction()
                            + " ttl=" + ttlSeconds + "s", null);
        }
        // 终态保留期清理（按 decidedAt/createdAt）
        long cutoff = now - retentionSeconds * 1000L;
        requests.entrySet().removeIf(e -> {
            ApprovalRequest r = e.getValue();
            if (r.getStatus() == ApprovalRequest.Status.PENDING) {
                return false;
            }
            long touched = r.getDecidedAt() > 0 ? r.getDecidedAt() : r.getCreatedAt();
            return touched < cutoff;
        });
    }

    /** 当前 PENDING 数量。 */
    public int pendingCount() {
        return (int) requests.values().stream()
                .filter(r -> r.getStatus() == ApprovalRequest.Status.PENDING)
                .count();
    }

    /** 全部申请单数量（测试/诊断）。 */
    public int size() {
        return requests.size();
    }

    // =====================================================================
    // 内部
    // =====================================================================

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
