package io.aerofleet.cloud.gate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 自动命令审批门（2026-11-30 建立；2026-12-01 增加审批工作流）。
 *
 * <p>背景（architect 盘点确认的安全缺口）：云端 AI 不下发任何命令，但**非 AI 的
 * 自动路径**在无人确认下直接下发位置变更与 ARM/任务启动——
 * {@code ObstacleAvoidanceController} 的 {@code DO_REPOSITION}（位置变更）、
 * {@code UnattendedScheduler} 的 {@code arm + startMission}（无人值守起飞）。
 * ARM/TAKEOFF 有围栏预检，但「谁批准了这次自动起飞」此前没有任何痕迹。
 *
 * <p>门控语义（用户 2026-12-01 决策：1A「全部需人工确认」）：
 * <ul>
 *   <li><b>安全动作不拦</b>：紧急悬停（DO_SET_MODE）、限速（DO_CHANGE_SPEED）
 *       是「减少风险」的动作，永远放行；</li>
 *   <li><b>危险动作默认进入审批队列</b>：ARM_START_MISSION 落 PENDING 申请单、批准后由
 *       下一次调度周期按完整生命周期消费；OBSTACLE_REPOSITION（自动避障位置变更）
 *       批准后由 {@link ApprovedCommandDispatcher} 用申请单里审批人看到的坐标立即执行；</li>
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

    /**
     * 审批服务（可空：纯单测直接 new 构造器时为 null，此时危险动作一律硬拒绝）。
     * 包级可见：测试可直接注入（生产由 Spring 字段注入）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    ApprovalService approvalService;

    @org.springframework.beans.factory.annotation.Autowired
    public AutoCommandGate(
            @Value("${aerofleet.auto-command.require-approval:true}") boolean requireApproval) {
        this(requireApproval, null);
    }

    /** 测试/嵌入用：直接注入审批服务（生产走上面的 @Value 构造器 + 字段注入）。 */
    public AutoCommandGate(boolean requireApproval, ApprovalService approvalService) {
        this.requireApproval = requireApproval;
        this.approvalService = approvalService;
        if (!requireApproval) {
            log.warn("自动命令审批门已关闭（aerofleet.auto-command.require-approval=false）："
                    + "自动避障的位置变更与无人值守的 ARM/任务启动将直接下发，不再要求人工确认");
        }
    }

    /** 审批门判定结果：放行 / 已入审批队列 / 拒绝。 */
    public record Decision(Verdict verdict, Long approvalId, String reason) {

        /** 判定类型。 */
        public enum Verdict {
            /** 放行（逃生阀关闭时）。 */
            ALLOWED,
            /** 已创建 PENDING 申请单，等待人工批准。 */
            QUEUED,
            /** 拒绝（无执行实现 / 队列满 / 门未接线）。 */
            DENIED
        }

        public boolean isAllowed() {
            return verdict == Verdict.ALLOWED;
        }
    }

    /**
     * 危险动作判定（带审批工作流）。
     * <p>
     * 调用方必须按返回值行事：{@code ALLOWED} 才可下发；{@code QUEUED} 表示已挂起
     * 待人工批准（或分发动作已批准、等待分发器执行），调用方不得下发；
     * {@code DENIED} 表示不得下发。
     *
     * @param sysid    目标无人机
     * @param action   动作名（如 DO_REPOSITION / ARM_START_MISSION）
     * @param source   发起方（如 obstacle-avoidance / unattended-schedule）
     * @param params   动作参数快照（入申请单，供审批人判断；可空）
     * @param tenantId 提交方租户（null=未归属/全局；用于审批列表可见性）
     */
    public Decision decide(int sysid, String action, String source,
                           Map<String, Object> params, Integer tenantId) {
        if (!requireApproval) {
            log.info("自动命令放行（审批门关闭）：sysid={} action={} source={}", sysid, action, source);
            return new Decision(Decision.Verdict.ALLOWED, null, "approval gate disabled");
        }
        if (approvalService == null || !approvalService.supports(action)) {
            log.warn("自动命令被拒绝（该动作未纳入审批管理）：sysid={} action={} source={} "
                            + "（不得自动执行；需人工经 GCS/API 下发）",
                    sysid, action, source);
            return new Decision(Decision.Verdict.DENIED, null,
                    "action is not approval-managed: " + action);
        }
        if (approvalService.isDispatched(action)) {
            // 分发器动作（自动避障位置变更）：批准后由 ApprovedCommandDispatcher 异步执行，
            // 本门只负责入队/去重，绝不在此消费——自动路径本次报告不发送任何命令。
            ApprovalRequest request =
                    approvalService.submit(sysid, action, source, params, tenantId);
            if (request == null) {
                log.warn("自动命令被拒绝（审批队列已满或冷却中）：sysid={} action={} source={}",
                        sysid, action, source);
                return new Decision(Decision.Verdict.DENIED, null,
                        "approval queue unavailable (full or cooldown)");
            }
            if (request.getStatus() == ApprovalRequest.Status.APPROVED) {
                log.info("自动命令已获批准、等待分发执行：approval={} sysid={} action={} source={}",
                        request.getId(), sysid, action, source);
                return new Decision(Decision.Verdict.QUEUED, request.getId(),
                        "approved; awaiting dispatcher");
            }
            log.info("自动命令已入审批队列：approval={} sysid={} action={} source={}",
                    request.getId(), sysid, action, source);
            return new Decision(Decision.Verdict.QUEUED, request.getId(), "pending human approval");
        }
        // 先消费已批准且未执行的申请单（人工批准后的下一周期按完整生命周期执行）
        ApprovalRequest approved =
                approvalService.consumeApproved(sysid, action, source, params, tenantId);
        if (approved != null) {
            log.info("自动命令使用已批准申请单执行：approval={} sysid={} action={} source={}",
                    approved.getId(), sysid, action, source);
            return new Decision(Decision.Verdict.ALLOWED, approved.getId(), "approved");
        }
        ApprovalRequest request = approvalService.submit(sysid, action, source, params, tenantId);
        if (request == null) {
            log.warn("自动命令被拒绝（审批队列不可用/已满）：sysid={} action={} source={}",
                    sysid, action, source);
            return new Decision(Decision.Verdict.DENIED, null, "approval queue unavailable");
        }
        log.info("自动命令已入审批队列：approval={} sysid={} action={} source={}",
                request.getId(), sysid, action, source);
        return new Decision(Decision.Verdict.QUEUED, request.getId(), "pending human approval");
    }

    /**
     * 回写一次执行尝试结果（由消费了批准/逃生阀放行的自动路径调用）。
     */
    public void recordApprovalAttempt(Long approvalId, boolean success, String detail) {
        if (approvalId != null && approvalService != null) {
            approvalService.recordAttempt(approvalId, success, detail);
        }
    }

    /**
     * 危险动作放行判定（旧接口，保留给单测/兼容；不做审批入队）。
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
