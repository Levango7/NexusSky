package io.aerofleet.cloud.gate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AutoCommandGate 单测。
 *
 * <p>两代语义都钉住：
 * <ul>
 *   <li>2026-11-30 旧接口 allowDangerousAutoCommand：默认拒绝、显式关闭放行；</li>
 *   <li>2026-12-01 审批工作流 decide（用户决策 1A）：首次 → QUEUED；
 *       人工批准后下一次 decide 消费批准 → ALLOWED（携带 approvalId）；
 *       执行回写后再次 decide → 重新入队；未纳入审批管理的动作保持 DENIED。</li>
 * </ul>
 */
@DisplayName("自动命令审批门：拒绝 / 入队 / 消费批准 / 放行")
class AutoCommandGateTest {

    private static ApprovalService approvalService() {
        return new ApprovalService(300, 100, 3600, 604800);
    }

    @Test
    @DisplayName("默认（require-approval=true）：旧接口危险动作被拒绝")
    void defaultDeniesDangerousAutoCommand() {
        AutoCommandGate gate = new AutoCommandGate(true);
        assertThat(gate.isRequireApproval()).isTrue();
        assertThat(gate.allowDangerousAutoCommand(1, "DO_REPOSITION", "obstacle-avoidance")).isFalse();
        assertThat(gate.allowDangerousAutoCommand(1, "ARM_START_MISSION", "unattended-schedule")).isFalse();
    }

    @Test
    @DisplayName("显式关闭（require-approval=false）：旧接口危险动作放行（逃生阀）")
    void explicitDisableAllowsDangerousAutoCommand() {
        AutoCommandGate gate = new AutoCommandGate(false);
        assertThat(gate.isRequireApproval()).isFalse();
        assertThat(gate.allowDangerousAutoCommand(1, "DO_REPOSITION", "obstacle-avoidance")).isTrue();
        assertThat(gate.allowDangerousAutoCommand(1, "ARM_START_MISSION", "unattended-schedule")).isTrue();
    }

    @Test
    @DisplayName("decide：默认拒绝 + 无审批服务（纯单测构造）→ DENIED")
    void decideDeniedWithoutApprovalService() {
        AutoCommandGate gate = new AutoCommandGate(true);
        AutoCommandGate.Decision decision =
                gate.decide(9, "ARM_START_MISSION", "unattended-schedule", Map.of(), 7);
        assertThat(decision.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.DENIED);
        assertThat(decision.approvalId()).isNull();
    }

    @Test
    @DisplayName("decide：首次 QUEUED → 批准后 ALLOWED（消费批准）→ 执行回写后重新 QUEUED")
    void decideQueuesThenConsumesApproval() {
        AutoCommandGate gate = new AutoCommandGate(true);
        ApprovalService approvals = approvalService();
        gate.approvalService = approvals;
        Map<String, Object> params = Map.of("dockId", 1L, "scheduleId", 2L);

        AutoCommandGate.Decision first =
                gate.decide(9, "ARM_START_MISSION", "unattended-schedule", params, 7);
        assertThat(first.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.QUEUED);
        assertThat(first.approvalId()).isNotNull();

        // 重复请求去重
        AutoCommandGate.Decision again =
                gate.decide(9, "ARM_START_MISSION", "unattended-schedule", params, 7);
        assertThat(again.approvalId()).isEqualTo(first.approvalId());
        assertThat(approvals.size()).isEqualTo(1);

        // 批准后：下一次 decide 消费批准 → ALLOWED
        approvals.approve(first.approvalId(), "alice", "ok", "", 7);
        AutoCommandGate.Decision consumed =
                gate.decide(9, "ARM_START_MISSION", "unattended-schedule", params, 7);
        assertThat(consumed.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.ALLOWED);
        assertThat(consumed.approvalId()).isEqualTo(first.approvalId());

        // 执行成功回写后：不再消费，重新入队
        gate.recordApprovalAttempt(consumed.approvalId(), true, "accepted");
        AutoCommandGate.Decision requeued =
                gate.decide(9, "ARM_START_MISSION", "unattended-schedule", params, 7);
        assertThat(requeued.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.QUEUED);
        assertThat(requeued.approvalId()).isNotEqualTo(first.approvalId());
    }

    @Test
    @DisplayName("decide：未纳入审批管理的动作（DO_REPOSITION）保持 DENIED，不入队")
    void decideDeniesUnmanagedAction() {
        AutoCommandGate gate = new AutoCommandGate(true);
        gate.approvalService = approvalService();

        AutoCommandGate.Decision decision =
                gate.decide(9, "DO_REPOSITION", "obstacle-avoidance", Map.of(), 7);

        assertThat(decision.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.DENIED);
        assertThat(gate.approvalService.size()).isZero();
    }

    @Test
    @DisplayName("decide：逃生阀关闭（require-approval=false）→ ALLOWED，不入队")
    void decideAllowedWhenGateDisabled() {
        AutoCommandGate gate = new AutoCommandGate(false);
        gate.approvalService = approvalService();

        AutoCommandGate.Decision decision =
                gate.decide(9, "ARM_START_MISSION", "unattended-schedule", Map.of(), 7);

        assertThat(decision.isAllowed()).isTrue();
        assertThat(gate.approvalService.size()).isZero();
    }

    @Test
    @DisplayName("decide：分发动作 OBSTACLE_REPOSITION 只入队不消费（批准前后均 QUEUED）")
    void obstacleRepositionQueuesAndNeverConsumes() {
        AutoCommandGate gate = new AutoCommandGate(true);
        ApprovalService approvals = approvalService();
        gate.approvalService = approvals;
        Map<String, Object> params = Map.of("lat", 45.0, "lon", -73.0, "alt", 50.0);

        AutoCommandGate.Decision first =
                gate.decide(9, "OBSTACLE_REPOSITION", "obstacle-avoidance", params, 7);
        assertThat(first.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.QUEUED);
        assertThat(first.approvalId()).isNotNull();

        // 批准后门仍不消费：执行由 ApprovedCommandDispatcher 负责（批准即执行通道）
        approvals.approve(first.approvalId(), "alice", "", "", 7);
        AutoCommandGate.Decision afterApproval =
                gate.decide(9, "OBSTACLE_REPOSITION", "obstacle-avoidance", params, 7);
        assertThat(afterApproval.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.QUEUED);
        assertThat(afterApproval.approvalId()).isEqualTo(first.approvalId());
        assertThat(approvals.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("decide：分发动作执行结算后冷却期内 DENIED（不新建申请单）")
    void obstacleRepositionDeniedDuringCooldown() {
        AutoCommandGate gate = new AutoCommandGate(true);
        ApprovalService approvals = approvalService();
        gate.approvalService = approvals;
        Map<String, Object> params = Map.of("lat", 45.0, "lon", -73.0, "alt", 50.0);

        AutoCommandGate.Decision first =
                gate.decide(9, "OBSTACLE_REPOSITION", "obstacle-avoidance", params, 7);
        approvals.approve(first.approvalId(), "alice", "", "", 7);
        approvals.recordAttempt(first.approvalId(), true, "executed");

        AutoCommandGate.Decision cooled =
                gate.decide(9, "OBSTACLE_REPOSITION", "obstacle-avoidance", params, 7);
        assertThat(cooled.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.DENIED);
        assertThat(approvals.size()).isEqualTo(1);

        // 冷却结束后可重新申请
        approvals.obstacleCooldownSeconds = 0;
        AutoCommandGate.Decision requeued =
                gate.decide(9, "OBSTACLE_REPOSITION", "obstacle-avoidance", params, 7);
        assertThat(requeued.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.QUEUED);
        assertThat(requeued.approvalId()).isNotEqualTo(first.approvalId());
    }
}
