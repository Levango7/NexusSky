package io.aerofleet.cloud.gate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 自动命令审批门（2026-11-30）：非人工路径的「危险动作」下发前必须经过此门。
 *
 * <p>背景（architect 盘点确认的安全缺口）：云端 AI 不下发任何命令，但**非 AI 的
 * 自动路径**在无人确认下直接下发位置变更与 ARM/任务启动——
 * {@code ObstacleAvoidanceController} 的 {@code DO_REPOSITION}（位置变更）、
 * {@code UnattendedScheduler} 的 {@code arm + startMission}（无人值守起飞）。
 * ARM/TAKEOFF 有围栏预检，但「谁批准了这次自动起飞」此前没有任何痕迹。
 *
 * <p>门控语义：
 * <ul>
 *   <li><b>安全动作不拦</b>：紧急悬停（DO_SET_MODE）、限速（DO_CHANGE_SPEED）
 *       是「减少风险」的动作，永远放行；</li>
 *   <li><b>危险动作默认拒绝</b>：位置变更 / ARM / 启动任务默认被拦截并记 WARN，
 *       需人工下发（GCS/API）或显式关闭审批门；</li>
 *   <li><b>逃生阀</b>：{@code aerofleet.auto-command.require-approval=false}
 *       显式关闭（演示/无人值守部署），启动时打 WARN 让风险可见——与 C5 签名
 *       策略同哲学：fail-closed 默认 + 显式开关 + 重开条件。</li>
 * </ul>
 */
@Component
public class AutoCommandGate {

    private static final Logger log = LoggerFactory.getLogger(AutoCommandGate.class);

    /** 自动路径的危险动作是否要求人工审批（默认 true=安全）。 */
    private final boolean requireApproval;

    public AutoCommandGate(
            @Value("${aerofleet.auto-command.require-approval:true}") boolean requireApproval) {
        this.requireApproval = requireApproval;
        if (!requireApproval) {
            log.warn("自动命令审批门已关闭（aerofleet.auto-command.require-approval=false）："
                    + "自动避障的位置变更与无人值守的 ARM/任务启动将直接下发，不再要求人工确认");
        }
    }

    /**
     * 危险动作放行判定。
     *
     * @param sysid  目标无人机
     * @param action 动作名（如 DO_REPOSITION / ARM_START_MISSION）
     * @param source 发起方（如 obstacle-avoidance / unattended-schedule）
     * @return true=放行；false=被审批门拦截（调用方不得下发，且应留下可见记录）
     */
    public boolean allowDangerousAutoCommand(int sysid, String action, String source) {
        if (requireApproval) {
            log.warn("自动命令被审批门拦截（需人工确认）：sysid={} action={} source={} "
                            + "（aerofleet.auto-command.require-approval=true；"
                            + "人工下发或置 false 可放行）",
                    sysid, action, source);
            return false;
        }
        log.info("自动命令放行（审批门关闭）：sysid={} action={} source={}", sysid, action, source);
        return true;
    }

    /** 当前是否要求审批（供调用方在拦截后决定挂起语义）。 */
    public boolean isRequireApproval() {
        return requireApproval;
    }
}
