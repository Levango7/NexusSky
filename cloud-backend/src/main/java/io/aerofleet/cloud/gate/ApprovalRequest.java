package io.aerofleet.cloud.gate;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自动命令审批申请单（2026-12-01，用户决策 1A：自动路径的危险动作全部需人工确认）。
 * <p>
 * 由 {@link ApprovalService#submit} 创建，状态迁移：
 * {@code PENDING → APPROVED → (executed / FAILED)}，或 {@code PENDING → REJECTED/EXPIRED}。
 * 状态迁移由 {@link ApprovalService} 在 {@code synchronized (request)} 下执行。
 * <p>
 * 分发器消费类动作（{@link ApprovalService#isDispatched}）在 APPROVED 后由
 * {@code ApprovedCommandDispatcher} 认领执行：{@link #getClaimedBy()} /
 * {@link #getClaimedAt()} 为执行租约，{@link #getSettledAt()} 为结算时间
 * （执行/拒绝/过期的终态时刻，用于同键重申请的冷却窗口）。
 */
public class ApprovalRequest {

    /** 申请状态。 */
    public enum Status {
        /** 等待人工确认。 */
        PENDING,
        /** 已批准（可能已执行，见 {@link #isExecuted()}）。 */
        APPROVED,
        /** 已拒绝。 */
        REJECTED,
        /** 超时未处理（自动过期）。 */
        EXPIRED,
        /** 已批准但执行失败（见 {@link #getExecutionError()}）。 */
        FAILED
    }

    private final long id;
    private final int sysid;
    private final String action;
    private final String source;
    private final Map<String, Object> params;
    private final Integer tenantId;
    private final long createdAt;
    /** 有效期：PENDING 时为审批窗口；批准后延长为「等待调度周期消费」的窗口。 */
    private volatile long expiresAt;

    private volatile Status status = Status.PENDING;
    private volatile String decidedBy;
    private volatile long decidedAt;
    private volatile String decisionReason;
    private volatile boolean executed;
    private volatile String executionError;
    /** 执行认领者（分发器执行租约；null=未被认领）。 */
    private volatile String claimedBy;
    private volatile long claimedAt;
    /** 终态结算时刻（执行成功/失败、拒绝、过期）；0=尚未结算。 */
    private volatile long settledAt;

    public ApprovalRequest(long id, int sysid, String action, String source,
                           Map<String, Object> params, Integer tenantId,
                           long createdAt, long expiresAt) {
        this.id = id;
        this.sysid = sysid;
        this.action = action;
        this.source = source;
        this.params = params == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(params));
        this.tenantId = tenantId;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
    }

    public long getId() {
        return id;
    }

    public int getSysid() {
        return sysid;
    }

    public String getAction() {
        return action;
    }

    public String getSource() {
        return source;
    }

    public Map<String, Object> getParams() {
        return params;
    }

    /** 计划归属租户（null=全局/未归属；列表可见性按租户过滤）。 */
    public Integer getTenantId() {
        return tenantId;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public long getExpiresAt() {
        return expiresAt;
    }

    void setExpiresAt(long expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Status getStatus() {
        return status;
    }

    void setStatus(Status status) {
        this.status = status;
    }

    public String getDecidedBy() {
        return decidedBy;
    }

    void setDecidedBy(String decidedBy) {
        this.decidedBy = decidedBy;
    }

    public long getDecidedAt() {
        return decidedAt;
    }

    void setDecidedAt(long decidedAt) {
        this.decidedAt = decidedAt;
    }

    public String getDecisionReason() {
        return decisionReason;
    }

    void setDecisionReason(String decisionReason) {
        this.decisionReason = decisionReason;
    }

    public boolean isExecuted() {
        return executed;
    }

    void setExecuted(boolean executed) {
        this.executed = executed;
    }

    public String getExecutionError() {
        return executionError;
    }

    void setExecutionError(String executionError) {
        this.executionError = executionError;
    }

    /** 执行认领者（仅分发器消费类动作使用）。 */
    public String getClaimedBy() {
        return claimedBy;
    }

    void setClaimedBy(String claimedBy) {
        this.claimedBy = claimedBy;
    }

    /** 认领时刻（epoch ms；租约期内阻止重复执行）。 */
    public long getClaimedAt() {
        return claimedAt;
    }

    void setClaimedAt(long claimedAt) {
        this.claimedAt = claimedAt;
    }

    /** 终态结算时刻（epoch ms；0=尚未结算）。 */
    public long getSettledAt() {
        return settledAt;
    }

    void setSettledAt(long settledAt) {
        this.settledAt = settledAt;
    }
}
