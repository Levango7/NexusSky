package io.aerofleet.cloud.gate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AutoCommandGate 单测（2026-11-30 安全缺口后半段）。
 *
 * <p>自动路径的「危险动作」（避障位置变更 / 无人值守 ARM+启动任务）默认必须被
 * 审批门拦截；仅显式 require-approval=false 才放行。安全动作（悬停/限速）不经过
 * 此门（在调用点直接放行），本测试只钉门本身的两态语义。
 */
@DisplayName("自动命令审批门：默认拒绝 / 显式关闭放行")
class AutoCommandGateTest {

    @Test
    @DisplayName("默认（require-approval=true）：危险动作被拒绝")
    void defaultDeniesDangerousAutoCommand() {
        AutoCommandGate gate = new AutoCommandGate(true);
        assertThat(gate.isRequireApproval()).isTrue();
        assertThat(gate.allowDangerousAutoCommand(1, "DO_REPOSITION", "obstacle-avoidance")).isFalse();
        assertThat(gate.allowDangerousAutoCommand(1, "ARM_START_MISSION", "unattended-schedule")).isFalse();
    }

    @Test
    @DisplayName("显式关闭（require-approval=false）：危险动作放行（逃生阀）")
    void explicitDisableAllowsDangerousAutoCommand() {
        AutoCommandGate gate = new AutoCommandGate(false);
        assertThat(gate.isRequireApproval()).isFalse();
        assertThat(gate.allowDangerousAutoCommand(1, "DO_REPOSITION", "obstacle-avoidance")).isTrue();
        assertThat(gate.allowDangerousAutoCommand(1, "ARM_START_MISSION", "unattended-schedule")).isTrue();
    }
}
