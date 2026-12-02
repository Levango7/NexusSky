package io.aerofleet.cloud.gate;

/**
 * 审批通过事件（2026-12-02，PR3b-2）。
 * <p>
 * 由 {@link ApprovalService#approve} 在状态置为 APPROVED 之后发布；
 * {@link ApprovedCommandDispatcher} 只处理 {@link ApprovalService#isDispatched}
 * 的动作（批准即由分发器执行），其余动作仍由各自的调度周期消费。
 * <p>
 * 监听方必须保持轻量（事件在 HTTP 线程内同步派发）：分发器只入队，绝不在此执行命令。
 */
public record ApprovalApprovedEvent(long approvalId, String action) {
}
