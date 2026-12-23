package io.aerofleet.cloud.gate;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.audit.AuditService;
import io.aerofleet.cloud.security.TenantContext;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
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
 * <b>分发器消费语义（PR3b-2，2026-12-02）</b>：自动避障的位置变更（
 * {@code OBSTACLE_REPOSITION}）时效性强且没有"下一周期"，批准后由
 * {@link ApprovedCommandDispatcher} 认领执行（批准事件驱动 + 扫描兜底），
 * 执行使用申请单里审批人看到的坐标；本服务提供认领租约（{@link #claimForExecution}）
 * 与按动作区分的批准窗口，门（{@link AutoCommandGate}）对该类动作只入队、不消费。
 * <p>
 * 语义要点：去重（同键+同参数；分发动作按目标容差）、PENDING 上限（fail-closed）、
 * TTL 过期、终态保留期、租户可见性；每个状态迁移写审计哈希链。
 */
@Component
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    /** 受审批管理的动作（有消费方，可按完整生命周期执行）。 */
    private static final Set<String> APPROVAL_MANAGED_ACTIONS =
            Set.of("ARM_START_MISSION", "OBSTACLE_REPOSITION", "FLEET_REPOSITION",
                    "FORMATION_REPOSITION");

    /**
     * 由 {@link ApprovedCommandDispatcher} 异步消费的动作（批准即由分发器执行）。
     * 与 ARM_START_MISSION 的「下一次调度周期消费」不同：位置变更必须在批准后立即
     * 经统一分发通道执行，且执行使用申请单里审批人看到的坐标。
     */
    private static final Set<String> DISPATCHED_ACTIONS = Set.of(
            "OBSTACLE_REPOSITION", "FLEET_REPOSITION", "FORMATION_REPOSITION");

    /** 分发动作同键目标容差：超出则旧 PENDING 作废、按新目标重新申请。 */
    private static final double TARGET_TOLERANCE_M = 10.0;

    /** 审批结果码（Controller 映射 HTTP 状态）。 */
    public enum Code {
        /** 已批准（等待下一次调度周期消费执行）。 */
        APPROVED,
        /** 已拒绝。 */
        REJECTED,
        /** 申请不存在/对当前租户不可见。 */
        NOT_FOUND,
        /** 申请不在 PENDING（重复批准/已过期）。 */
        CONFLICT,
        /** 状态落库失败：已回滚内存变更，调用方应重试（HTTP 503）。 */
        PERSIST_FAILED
    }

    /** 审批操作结果。 */
    public record Outcome(Code code, ApprovalRequest request) {
    }

    private final int ttlSeconds;
    private final int maxPending;
    private final int retentionSeconds;
    /** 批准后的消费窗口：cron 间隔可能很长，APPROVED 单在窗口内不会因保留期被清掉。 */
    private final int approvedTtlSeconds;
    /** 分发动作结算后的重申请冷却（秒）：避免执行后障碍报告继续刷屏。 */
    @Value("${aerofleet.approval.obstacle-cooldown-seconds:30}")
    int obstacleCooldownSeconds = 30;
    /** 分发动作批准后的执行窗口（秒）：位置变更基于当时障碍态势，不能沿用 7 天窗口。 */
    @Value("${aerofleet.approval.obstacle-approved-window-seconds:120}")
    int obstacleApprovedWindowSeconds = 120;
    /** 执行认领租约（毫秒）：认领后阻止重复执行；执行者崩溃后租约过期可重试。 */
    volatile long claimLeaseMs = 30_000;
    private volatile AuditService auditService;
    private volatile ApplicationEventPublisher eventPublisher;
    /** 申请单持久化仓库（V45；纯单测构造时为 null，自动降级为纯内存）。 */
    @Autowired(required = false)
    private ApprovalTicketRepository ticketRepository;
    /** 持久化总开关：false 时保持纯内存语义，不落库、不读穿。 */
    @Value("${aerofleet.approval.persist:true}")
    private boolean persist = true;
    private final AtomicLong idGenerator = new AtomicLong(1);
    private final AtomicLong persistFailures = new AtomicLong();
    private final ConcurrentHashMap<Long, ApprovalRequest> requests = new ConcurrentHashMap<>();
    private static final ObjectMapper TICKET_MAPPER = new ObjectMapper();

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

    /**
     * 启动读穿：把库中未终态、以及保留/冷却窗口内的终态申请单重建进内存。
     * <p>
     * 只解决<b>单实例重启存活</b>；多实例共享/分布式认领租约仍属后续
     * （决策记录 2026-12-01「已知边界」）。idGenerator 跳到 max(id)+1，
     * 避免跨重启复用申请单 ID。
     */
    @PostConstruct
    void restoreTickets() {
        if (!persist || ticketRepository == null) {
            return;
        }
        try {
            long cutoff = System.currentTimeMillis() - retentionSeconds * 1000L;
            List<ApprovalTicketEntity> candidates = ticketRepository.findRestoreCandidates(cutoff);
            long maxId = 0;
            for (ApprovalTicketEntity entity : candidates) {
                ApprovalRequest restored = entity.toRequest();
                requests.put(restored.getId(), restored);
                maxId = Math.max(maxId, restored.getId());
            }
            idGenerator.set(maxId + 1);
            if (!candidates.isEmpty()) {
                log.info("审批申请单已从数据库恢复：count={}", candidates.size());
            }
        } catch (Exception e) {
            // 启动读穿失败不阻断审批门：内存态仍可继续工作，但本次重启
            // 会丢失历史申请单——用 ERROR 让可观测面看见，不用静默降级冒充正常。
            log.error("审批申请单恢复失败，审批服务降级为纯内存：{}", e.getMessage());
        }
    }

    /** 审计服务（可空：纯单测不注入；缺失时审批照常工作、仅少审计记录）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAuditService(AuditService auditService) {
        this.auditService = auditService;
    }

    /** 批准事件发布器（可空：纯单测不注入；缺失时靠分发器扫描兜底）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEventPublisher(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    /** 该动作是否受审批管理（有消费方可按完整生命周期执行）。 */
    public boolean supports(String action) {
        return action != null && APPROVAL_MANAGED_ACTIONS.contains(action);
    }

    /** 该动作是否由已批准命令分发器异步执行（批准即执行）。 */
    public boolean isDispatched(String action) {
        return action != null && DISPATCHED_ACTIONS.contains(action);
    }

    /**
     * 创建（或复用）一张 PENDING 申请单。
     * <p>
     * 调度周期动作的去重键 = sysid + action + source + 租户 + <b>参数快照</b>
     * （dockId/scheduleId 等）：不同 schedule 共用同一 sysid 时不会复用旧单，
     * 审批所见与将要执行的任务一致。
     * <p>
     * 分发动作（{@link #isDispatched}）按「基础键 + 目标容差」处理，见
     * {@link #submitDispatched}：目标坐标每个报告都会因飞机移动/机头变化而微变，
     * 逐字节一致去重会导致审批队列刷屏。
     *
     * @return 申请单；动作不支持、队列满或冷却中时返回 null（调用方保持"拒绝"语义）
     */
    public synchronized ApprovalRequest submit(int sysid, String action, String source,
                                               Map<String, Object> params, Integer tenantId) {
        if (!supports(action)) {
            return null;
        }
        if (isDispatched(action)) {
            return submitDispatched(sysid, action, source, params, tenantId);
        }
        for (ApprovalRequest existing : requests.values()) {
            if (existing.getStatus() == ApprovalRequest.Status.PENDING
                    && sameKey(existing, sysid, action, source, params, tenantId)) {
                return existing;
            }
        }
        return create(sysid, action, source, params, tenantId);
    }

    /** 创建申请单（PENDING 上限 fail-closed + 审计；调用方已持服务锁）。 */
    private ApprovalRequest create(int sysid, String action, String source,
                                   Map<String, Object> params, Integer tenantId) {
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
        if (!persistTicket(request)) {
            // fail-closed：库里没有这张单，内存里有 = 重启后凭空消失的"幽灵审批"。
            // 撤掉内存单并按"未创建"返回（调用方保持拒绝语义），不让它进入审批流。
            requests.remove(id, request);
            return null;
        }
        audit("system", "APPROVAL_REQUESTED", id,
                "sysid=" + sysid + " action=" + action + " source=" + source
                        + " tenant=" + tenantId + " params=" + params + " ttl=" + ttlSeconds + "s",
                null);
        log.info("自动命令申请已入队：approval={} sysid={} action={} source={} ttl={}s",
                id, sysid, action, source, ttlSeconds);
        return request;
    }

    /**
     * 分发动作的去重/作废语义（障碍反方向的目标坐标每个报告都可能微变）：
     * <ul>
     *   <li>同键 PENDING 且目标在 {@link #TARGET_TOLERANCE_M} 内 → 复用（不重复打扰审批人）；</li>
     *   <li>同键 PENDING 但目标已移动 >10m → 旧单作废（EXPIRED, superseded）、按新目标新建；</li>
     *   <li>同键 APPROVED 未执行 → 复用（已批准的旧目标优先执行，不得静默替换批准内容）；</li>
     *   <li>同键冷却窗口内刚结算（执行/拒绝/过期）→ 拒绝本次申请，避免刷屏。</li>
     * </ul>
     */
    private ApprovalRequest submitDispatched(int sysid, String action, String source,
                                             Map<String, Object> params, Integer tenantId) {
        Map<String, Object> effectiveParams = params == null ? Map.of() : params;
        long now = System.currentTimeMillis();
        ApprovalRequest pendingMatch = null;
        ApprovalRequest approvedMatch = null;
        boolean coolingDown = false;
        for (ApprovalRequest existing : requests.values()) {
            if (!sameBaseKey(existing, sysid, action, source, tenantId, effectiveParams)) {
                continue;
            }
            ApprovalRequest.Status status = existing.getStatus();
            if (status == ApprovalRequest.Status.PENDING) {
                if (targetCompatible(existing.getParams(), effectiveParams)) {
                    pendingMatch = existing;
                } else if (!supersede(existing, effectiveParams)) {
                    // 并发被批准/拒绝（supersede 空转）：按最新状态归类，
                    // 避免在 APPROVED 存量上再建第二张 PENDING（双执行）。
                    if (existing.getStatus() == ApprovalRequest.Status.APPROVED
                            && !existing.isExecuted()) {
                        approvedMatch = existing;
                    }
                }
            } else if (status == ApprovalRequest.Status.APPROVED && !existing.isExecuted()) {
                approvedMatch = existing;
            } else if (existing.getSettledAt() > 0
                    && now - existing.getSettledAt() < obstacleCooldownSeconds * 1000L) {
                coolingDown = true;
            }
        }
        if (pendingMatch != null) {
            return pendingMatch;
        }
        if (approvedMatch != null) {
            return approvedMatch;
        }
        if (coolingDown) {
            log.info("分发动作冷却中（{}s）：sysid={} action={}，忽略本次申请",
                    obstacleCooldownSeconds, sysid, action);
            return null;
        }
        return create(sysid, action, source, params, tenantId);
    }

    /**
     * 作废一张仍 PENDING 的旧申请单（目标已变化，审批所见将与将执行内容不一致）。
     *
     * @return true=已作废；false=锁内复核发现状态已不是 PENDING（并发批准/拒绝，调用方按最新状态处理）
     */
    private boolean supersede(ApprovalRequest request, Map<String, Object> newParams) {
        synchronized (request) {
            if (request.getStatus() != ApprovalRequest.Status.PENDING) {
                return false;
            }
            request.setStatus(ApprovalRequest.Status.EXPIRED);
            request.setDecidedAt(System.currentTimeMillis());
            request.setDecisionReason("superseded: target changed >"
                    + (int) TARGET_TOLERANCE_M + "m; new params=" + newParams);
        }
        persistTicket(request);
        audit("system", "APPROVAL_SUPERSEDED", request.getId(),
                "sysid=" + request.getSysid() + " action=" + request.getAction()
                        + " reason=target moved; new params=" + newParams, null);
        log.info("审批申请已作废（目标变化 >{}m）：approval={} sysid={} action={}",
                (int) TARGET_TOLERANCE_M, request.getId(), request.getSysid(),
                request.getAction());
        return true;
    }

    /**
     * 认领一张分发动作的已批准申请单（CAS/租约语义：租约内只会有一个执行者）。
     * <p>
     * 批准窗口按动作区分：分发动作使用短窗口（默认 120s），过期即失效并标记 EXPIRED
     * ——避免服务重启后执行数天前批准的位置变更。
     *
     * @return 认领成功返回申请单；非分发动作/非 APPROVED/已执行/已过期/租约未释放 → null
     */
    public ApprovalRequest claimForExecution(long id) {
        ApprovalRequest r = requests.get(id);
        if (r == null || !isDispatched(r.getAction())) {
            return null;
        }
        synchronized (r) {
            long now = System.currentTimeMillis();
            if (r.getStatus() != ApprovalRequest.Status.APPROVED || r.isExecuted()) {
                return null;
            }
            if (now > r.getExpiresAt()) {
                r.setStatus(ApprovalRequest.Status.EXPIRED);
                r.setDecidedAt(now);
                r.setSettledAt(now);
                r.setDecisionReason("approved but not executed within "
                        + approvedWindowSeconds(r.getAction()) + "s");
                audit("system", "APPROVAL_EXPIRED", id,
                        "sysid=" + r.getSysid() + " action=" + r.getAction()
                                + " approved but not executed in window", null);
                return null;
            }
            if (r.getClaimedBy() != null && now - r.getClaimedAt() < claimLeaseMs) {
                return null; // 另一个执行者持有租约
            }
            r.setClaimedBy("approved-command-dispatcher");
            r.setClaimedAt(now);
            persistTicket(r);
            return r;
        }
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
     * 按任务作用域撤回 PENDING 申请单（计划中止时用，PR4）。
     * <p>
     * 只撤 PENDING：APPROVED（等分发）与终态不动——已批准的授权由调用方按业务语义处理。
     * 作用域匹配 {@link #scopeOf}（missionRef/formationId），
     * {@code missionRef="orch-plan:<id>"} 用于计划中止。
     *
     * @param scope  作用域值（如 {@code orch-plan:12}）
     * @param reason 撤回原因（写 decisionReason + 审计）
     * @return 撤回数量
     */
    public int cancelPendingByScope(String scope, String reason) {
        int cancelled = 0;
        long now = System.currentTimeMillis();
        for (ApprovalRequest r : requests.values()) {
            if (r.getStatus() != ApprovalRequest.Status.PENDING
                    || !Objects.equals(scopeOf(r.getParams()), scope)) {
                continue;
            }
            synchronized (r) {
                if (r.getStatus() != ApprovalRequest.Status.PENDING) {
                    continue;
                }
                r.setStatus(ApprovalRequest.Status.EXPIRED);
                r.setDecidedAt(now);
                r.setSettledAt(now);
                r.setDecisionReason(reason);
            }
            persistTicket(r);
            cancelled++;
            audit("system", "APPROVAL_EXPIRED", r.getId(),
                    "sysid=" + r.getSysid() + " action=" + r.getAction()
                            + " scope=" + scope + " reason=" + reason, null);
        }
        if (cancelled > 0) {
            log.info("按作用域撤回审批申请单：scope={} count={} reason={}",
                    scope, cancelled, reason);
        }
        return cancelled;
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
            r.setSettledAt(System.currentTimeMillis());
            if (!success) {
                r.setStatus(ApprovalRequest.Status.FAILED);
                r.setExecutionError(detail);
            }
        }
        persistTicket(r);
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
        long prevExpiresAt;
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
            prevExpiresAt = r.getExpiresAt();
            r.setStatus(ApprovalRequest.Status.APPROVED);
            r.setDecidedBy(approver);
            r.setDecidedAt(now);
            r.setDecisionReason(reason);
            // 批准后的消费窗口按动作区分：分发动作是「基于当时障碍态势的位置变更」，
            // 只给短窗口（默认 120s）；调度周期动作沿用长窗口（cron 间隔可能很长）。
            r.setExpiresAt(now + approvedWindowSeconds(r.getAction()) * 1000L);
        }
        if (!persistTicket(r)) {
            // 落库失败不能回 200：重启后以库为准水合，这条"已批准"会凭空消失
            // （审批人以为批了、系统永远不执行）；反之若库写成功而内存没改则更糟。
            // 这里回滚内存变更并明确告诉调用方失败（503），由人决定是否重试。
            synchronized (r) {
                if (r.getStatus() == ApprovalRequest.Status.APPROVED) {
                    r.setStatus(ApprovalRequest.Status.PENDING);
                    r.setDecidedBy(null);
                    r.setDecidedAt(0L);
                    r.setDecisionReason(null);
                    r.setExpiresAt(prevExpiresAt);
                }
            }
            log.error("审批批准落库失败，已回滚内存状态：approval={} sysid={} by={}",
                    id, r.getSysid(), approver);
            return new Outcome(Code.PERSIST_FAILED, r);
        }
        audit(approver, "APPROVAL_APPROVED", id,
                "sysid=" + r.getSysid() + " action=" + r.getAction()
                        + " reason=" + reason, ip);
        publishApproved(r);
        log.info("自动命令申请已批准（等待消费执行）：approval={} sysid={} action={} by={}",
                id, r.getSysid(), r.getAction(), approver);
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
            r.setSettledAt(System.currentTimeMillis());
        }
        if (!persistTicket(r)) {
            // 同 approve：拒绝落库失败则回滚为 PENDING 并返回 503，不假装已拒绝
            synchronized (r) {
                if (r.getStatus() == ApprovalRequest.Status.REJECTED) {
                    r.setStatus(ApprovalRequest.Status.PENDING);
                    r.setDecidedBy(null);
                    r.setDecidedAt(0L);
                    r.setDecisionReason(null);
                    r.setSettledAt(0L);
                }
            }
            log.error("审批拒绝落库失败，已回滚内存状态：approval={} sysid={} by={}",
                    id, r.getSysid(), approver);
            return new Outcome(Code.PERSIST_FAILED, r);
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
                    r.setSettledAt(now);
                    r.setDecisionReason("expired after " + ttlSeconds + "s");
                } else if (r.getStatus() == ApprovalRequest.Status.APPROVED
                        && !r.isExecuted() && now > r.getExpiresAt()) {
                    // 批准了但一直没等到调度周期/分发执行（或任务已不存在）：授权失效，需重新批准
                    r.setStatus(ApprovalRequest.Status.EXPIRED);
                    r.setDecidedAt(now);
                    r.setSettledAt(now);
                    r.setDecisionReason("approved but not consumed within "
                            + approvedWindowSeconds(r.getAction()) + "s");
                } else {
                    continue;
                }
            }
            persistTicket(r);
            audit("system", "APPROVAL_EXPIRED", r.getId(),
                    "sysid=" + r.getSysid() + " action=" + r.getAction()
                            + " status=" + r.getStatus() + " ttl=" + ttlSeconds
                            + "s approvedTtl=" + approvedTtlSeconds + "s", null);
        }
        long cutoff = now - retentionSeconds * 1000L;
        List<ApprovalRequest> removed = new ArrayList<>();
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
            if (touched < cutoff) {
                removed.add(r);
                return true;
            }
            return false;
        });
        deleteTickets(removed);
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
                && paramsEqual(r.getParams(), params == null ? Map.of() : params);
    }

    /** 分发动作的基础键（不含参数快照：目标坐标按容差比较）。 */
    private static boolean sameBaseKey(ApprovalRequest r, int sysid, String action, String source,
                                       Integer tenantId, Map<String, Object> params) {
        return r.getSysid() == sysid
                && r.getAction().equals(action)
                && Objects.equals(r.getSource(), source)
                && Objects.equals(r.getTenantId(), tenantId)
                && Objects.equals(scopeOf(r.getParams()), scopeOf(params));
    }

    /**
     * 分发动作的去重作用域：机队部署用 missionRef（含 planId），编队保持用
     * formationId；避障动作为 null。同一架飞机可能属于不同计划/编队，
     * 作用域必须进基础键，否则不同计划的申请单会互相串用/被静默替换。
     */
    private static Object scopeOf(Map<String, Object> params) {
        if (params == null) {
            return null;
        }
        Object scope = params.get("missionRef");
        if (scope == null) {
            scope = params.get("formationId");
        }
        return scope;
    }

    /** 按动作区的批准后执行窗口（秒）。 */
    private int approvedWindowSeconds(String action) {
        if (!isDispatched(action)) {
            return approvedTtlSeconds;
        }
        return Math.min(approvedTtlSeconds, Math.max(1, obstacleApprovedWindowSeconds));
    }

    /** 两张申请单的目标是否兼容（lat/lon 距离 ≤ 容差；缺坐标时退回参数全等）。 */
    private static boolean targetCompatible(Map<String, Object> a, Map<String, Object> b) {
        Double latA = asDouble(a.get("lat"));
        Double lonA = asDouble(a.get("lon"));
        Double latB = asDouble(b.get("lat"));
        Double lonB = asDouble(b.get("lon"));
        if (latA == null || lonA == null || latB == null || lonB == null) {
            return paramsEqual(a, b);
        }
        return distanceMeters(latA, lonA, latB, lonB) <= TARGET_TOLERANCE_M;
    }

    private static Double asDouble(Object value) {
        return value instanceof Number number ? number.doubleValue() : null;
    }

    /** 等距圆柱近似（<1km 尺度误差可忽略；仅用于去重判断，不用于导航）。 */
    private static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1) * Math.cos(Math.toRadians((lat1 + lat2) / 2));
        return 6371000.0 * Math.sqrt(dLat * dLat + dLon * dLon);
    }

    /**
     * 参数快照相等（数值类型等价）：JSON 往返会把 Long/Integer 归一化，
     * 去重语义不应因存储格式改变。
     */
    private static boolean paramsEqual(Map<String, Object> a, Map<String, Object> b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.size() != b.size()) {
            return false;
        }
        for (Map.Entry<String, Object> entry : a.entrySet()) {
            String key = entry.getKey();
            if (!b.containsKey(key)) {
                return false;
            }
            Object av = entry.getValue();
            Object bv = b.get(key);
            if (av instanceof Number an && bv instanceof Number bn) {
                if (av instanceof Float || av instanceof Double
                        || bv instanceof Float || bv instanceof Double) {
                    if (Double.compare(an.doubleValue(), bn.doubleValue()) != 0) {
                        return false;
                    }
                } else if (an.longValue() != bn.longValue()) {
                    return false;
                }
            } else if (!Objects.equals(av, bv)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 写穿：每次状态迁移后同步落库。
     * <p>
     * 返回是否成功。**不能静默吞异常**：落库失败意味着内存与库分叉——重启后
     * 以库为准水合，内存里"已批准/已拒绝"的结论会消失（丢批准）或反过来把已执行
     * 的单当成未执行（重复自动命令）。所以失败一律记 ERROR + 计数，交互路径
     * （create/approve/reject）据此回滚并 fail-closed，后台路径至少让可观测面看见。
     */
    private boolean persistTicket(ApprovalRequest request) {
        if (!persist || ticketRepository == null) {
            return true;
        }
        try {
            ticketRepository.save(ApprovalTicketEntity.fromRequest(request));
            return true;
        } catch (Exception e) {
            persistFailures.incrementAndGet();
            log.error("审批申请单写穿失败（内存与库已分叉）approval={} status={}：{}",
                    request.getId(), request.getStatus(), e.getMessage());
            return false;
        }
    }

    /** 终态清理同步删库；内存与库保持同一留存口径。 */
    private void deleteTickets(List<ApprovalRequest> removed) {
        if (!persist || ticketRepository == null || removed.isEmpty()) {
            return;
        }
        try {
            ticketRepository.deleteByIds(removed.stream()
                    .map(ApprovalRequest::getId).toList());
        } catch (Exception e) {
            persistFailures.incrementAndGet();
            log.error("审批申请单留存清理失败（库中残留将在下次重启被读回）count={}：{}",
                    removed.size(), e.getMessage());
        }
    }

    /** 写穿失败累计次数（可观测面；测试用于断言失败被计数而不是被吞）。 */
    long persistFailureCount() {
        return persistFailures.get();
    }

    /** 广播批准事件（分发器异步执行；发布失败不影响状态，扫描会兜底）。 */
    private void publishApproved(ApprovalRequest request) {
        ApplicationEventPublisher publisher = eventPublisher;
        if (publisher == null) {
            return;
        }
        try {
            publisher.publishEvent(new ApprovalApprovedEvent(request.getId(), request.getAction()));
        } catch (Exception e) {
            log.warn("审批批准事件发布失败 approval={}（扫描兜底仍会执行）：{}",
                    request.getId(), e.getMessage());
        }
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
