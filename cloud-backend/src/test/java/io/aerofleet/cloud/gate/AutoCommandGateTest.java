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
 *   <li>2026-11-30 旧接口 {@code allowDangerousAutoCommand}：默认拒绝、显式关闭放行；</li>
 *   <li>2026-12-01 审批工作流 {@code decide}（用户决策 1A）：有执行实现的动作入 PENDING
 *       队列（QUEUED + approvalId），无执行实现的动作保持 DENIED，逃生阀关闭时 ALLOWED。</li>
 * </ul>
 */
@DisplayName("自动命令审批门：拒绝 / 入队 / 放行")
class AutoCommandGateTest {

    /** 支持 ARM_START_MISSION 的桩执行器。 */
    private static final class FakeExecutor extends ApprovedCommandExecutor {
        FakeExecutor() {
            super(null);
        }

        @Override
        public boolean supports(String action) {
            return "ARM_START_MISSION".equals(action);
        }

        @Override
        public String execute(ApprovalRequest request) {
            return "accepted";
        }
    }

    private static ApprovalService approvalService() {
        return new ApprovalService(new FakeExecutor(), 300, 100, 3600);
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
    @DisplayName("decide：有执行实现的动作 → QUEUED + 可查询的 PENDING 申请单（去重）")
    void decideQueuesExecutableAction() {
        AutoCommandGate gate = new AutoCommandGate(true);
        gate.approvalService = approvalService();

        AutoCommandGate.Decision first =
                gate.decide(9, "ARM_START_MISSION", "unattended-schedule", Map.of("dockId", 1L), 7);
        assertThat(first.verdict()).isEqualTo(AutoCommandGate.Decision.Verdict.QUEUED);
        assertThat(first.approvalId()).isNotNull();
        assertThat(gate.approvalService.get(first.approvalId(), 7)).isNotNull();

        AutoCommandGate.Decision again =
                gate.decide(9, "ARM_START_MISSION", "unattended-schedule", Map.of("dockId", 1L), 7);
        assertThat(again.approvalId()).isEqualTo(first.approvalId());
        assertThat(gate.approvalService.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("decide：无执行实现的动作（DO_REPOSITION）保持 DENIED，不入队")
    void decideDeniesUnsupportedAction() {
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
}
