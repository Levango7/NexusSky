package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.mavlink.enums.MavEnums;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 已批准命令分发器（2026-12-02，PR3b-2）。
 *
 * <p>背景：自动避障的位置变更（{@code OBSTACLE_REPOSITION}）时效性强，没有「下一次
 * 调度周期」可言；人工批准后必须尽快执行，并且<b>执行的必须是审批人看到的坐标</b>
 * （不能用批准后重新计算的目标刷掉审批内容）。
 *
 * <p>通道设计（与 ARM_START_MISSION 的调度周期消费并存，互不侵占）：
 * <ul>
 *   <li><b>事件驱动</b>：{@link ApprovalService#approve} 发布
 *       {@link ApprovalApprovedEvent}，本分发器只入队（事件同步派发在 HTTP 线程，
 *       绝不在该线程执行任何命令）；</li>
 *   <li><b>扫描兜底</b>：定时扫描 APPROVED 且未执行的分发动作（重启/丢事件/发布失败）；</li>
 *   <li><b>认领租约</b>：{@link ApprovalService#claimForExecution} 保证同一申请单
 *       在租约内只被一个执行者消费；事件与扫描并发安全；</li>
 *   <li><b>只消费分发动作</b>：{@link #execute} 对非 {@link ApprovalService#isDispatched}
 *       动作直接返回（永不抢 ARM_START_MISSION）；</li>
 *   <li><b>失败即 FAILED</b>：任何前置校验/命令拒绝/异常都回写失败原因，需要重新批准，
 *       不自动重试（与 PR3a 的 recordAttempt 语义一致）。</li>
 * </ul>
 *
 * <p>执行前复核（fail-closed）：租户归属（设备租户 == 申请单租户）、在线、armed、
 * 目标参数有限性、GUIDED 可达、DO_REPOSITION 必须返回 ACCEPTED。
 */
@Component
public class ApprovedCommandDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ApprovedCommandDispatcher.class);

    private final ApprovalService approvals;
    private final DeviceRegistry registry;
    private final DroneCommandService commands;
    /** 单线程串行执行：命令通道天然顺序化，避免并发抢占同一链路。 */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "approved-command-dispatcher");
        thread.setDaemon(true);
        return thread;
    });
    /** 去重：同一申请单已在队列/执行中时不再重复入队。 */
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

    public ApprovedCommandDispatcher(ApprovalService approvals, DeviceRegistry registry,
                                     DroneCommandService commands) {
        this.approvals = approvals;
        this.registry = registry;
        this.commands = commands;
    }

    /** 批准事件入口：仅分发动作入队（轻量，不阻塞发布线程）。 */
    @EventListener
    public void onApprovalApproved(ApprovalApprovedEvent event) {
        if (!approvals.isDispatched(event.action())) {
            return;
        }
        enqueue(event.approvalId());
    }

    /**
     * 扫描兜底：重启/丢事件/发布失败时仍会执行已批准的分发动作。
     * 只挑 APPROVED + 未执行 + 分发动作，认领逻辑保证与事件路径不重复执行。
     */
    @Scheduled(fixedDelayString = "${aerofleet.approval.dispatch-interval-ms:2000}")
    public void dispatchApproved() {
        try {
            List<ApprovalRequest> approved = approvals.list(ApprovalRequest.Status.APPROVED, null);
            for (ApprovalRequest request : approved) {
                if (approvals.isDispatched(request.getAction()) && !request.isExecuted()) {
                    enqueue(request.getId());
                }
            }
        } catch (Exception e) {
            log.warn("已批准命令扫描失败（下轮重试）：{}", e.getMessage());
        }
    }

    void enqueue(long approvalId) {
        if (!inFlight.add(approvalId)) {
            return;
        }
        try {
            worker.submit(() -> {
                try {
                    execute(approvalId);
                } catch (Throwable t) {
                    log.warn("已批准命令执行异常 approval={}：{}", approvalId, t.toString());
                } finally {
                    inFlight.remove(approvalId);
                }
            });
        } catch (RuntimeException e) {
            inFlight.remove(approvalId);
            log.warn("已批准命令入队失败 approval={}：{}", approvalId, e.getMessage());
        }
    }

    /**
     * 认领并执行一条已批准申请单（包级可见：单测直接调用，生产由事件/扫描驱动）。
     * 认领失败（非分发动作/已被其他执行者持有租约/已过期）时静默返回。
     */
    void execute(long approvalId) {
        ApprovalRequest request = approvals.claimForExecution(approvalId);
        if (request == null) {
            return;
        }
        String failure = executeClaimed(request);
        boolean success = failure == null;
        approvals.recordAttempt(approvalId, success, success ? "executed" : failure);
        if (success) {
            log.info("已批准命令执行成功：approval={} sysid={} action={} params={}",
                    approvalId, request.getSysid(), request.getAction(), request.getParams());
        } else {
            log.warn("已批准命令执行失败（需重新批准）：approval={} sysid={} action={} reason={}",
                    approvalId, request.getSysid(), request.getAction(), failure);
        }
    }

    /**
     * 执行已认领的申请单。
     *
     * @return null=成功；否则失败原因（写入 FAILED/executionError，需重新批准）
     */
    private String executeClaimed(ApprovalRequest request) {
        try {
            if (!"OBSTACLE_REPOSITION".equals(request.getAction())) {
                return "unsupported dispatched action: " + request.getAction();
            }
            int sysid = request.getSysid();
            Integer deviceTenant = registry.tenantOf(sysid);
            if (!Objects.equals(deviceTenant, request.getTenantId())) {
                return "TENANT_MISMATCH: device=" + deviceTenant
                        + " request=" + request.getTenantId();
            }
            DroneSnapshot snap = registry.get(sysid);
            if (snap == null || !snap.online) {
                return "DRONE_OFFLINE";
            }
            if (!snap.armed) {
                return "NOT_ARMED";
            }
            Double lat = asDouble(request.getParams().get("lat"));
            Double lon = asDouble(request.getParams().get("lon"));
            Double alt = asDouble(request.getParams().get("alt"));
            if (lat == null || lon == null || alt == null
                    || !Double.isFinite(lat) || !Double.isFinite(lon) || !Double.isFinite(alt)
                    || Math.abs(lat) > 85.0 || Math.abs(lon) > 180.0 || alt <= 0) {
                return "INVALID_TARGET: lat=" + lat + " lon=" + lon + " alt=" + alt;
            }
            // ArduPilot AUTO 下 DO_REPOSITION 会被拒：先确保 GUIDED（失败不重定位）
            if (!commands.ensureGuided(sysid)) {
                return "GUIDED_SWITCH_FAILED";
            }
            int result = commands.command(sysid, MavEnums.MAV_CMD_DO_REPOSITION,
                    0, 0, 0, 0, lat.floatValue(), lon.floatValue(), alt.floatValue());
            if (result != MavEnums.MAV_RESULT_ACCEPTED) {
                // 围栏 DENY 返回非零且不抛异常：不得记成"避让成功"
                return "DO_REPOSITION rejected: MAV_RESULT=" + result;
            }
            return null;
        } catch (Exception e) {
            return "EXECUTION_ERROR: " + e.getMessage();
        }
    }

    private static Double asDouble(Object value) {
        return value instanceof Number number ? number.doubleValue() : null;
    }
}
