package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gate.AutoCommandGate;
import io.aerofleet.cloud.gate.RepositionExecutor;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.orch.FleetCommandSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 编排引擎机队执行端口（PR3b-3）。
 * <p>
 * 把引擎的部署请求落到云端执行面，执行用户决策 1A 的「危险动作需人工确认」：
 * <ul>
 *   <li><b>仅空中机</b>：离线/未解锁/在地面（relativeAlt≤0）的成员拒绝部署请求；</li>
 *   <li><b>逐机审批</b>：位置变更经 {@link AutoCommandGate} 进入审批队列
 *       （动作名 {@code FLEET_REPOSITION}，params 含目标坐标 + {@code missionRef}
 *       溯源）；人工批准后由 {@code ApprovedCommandDispatcher} 异步执行；</li>
 *   <li><b>逃生阀</b>：{@code require-approval=false} 时才直接经
 *       {@link RepositionExecutor} 下发（与自动避障逃生阀同语义）；</li>
 *   <li><b>载荷仅记录</b>：cell/relay/txPower 只写日志台账，绝不产生飞控命令。</li>
 * </ul>
 * 引擎对返回值的口径：true=已受理（已下发或已入审批队列），false=拒绝
 * （离线/未解锁/在地面/队列满/门拒绝）；引擎只记台账，不因单机拒绝而失败阶段。
 */
@Component
public class CloudFleetCommandSink implements FleetCommandSink {

    private static final Logger log = LoggerFactory.getLogger(CloudFleetCommandSink.class);

    private final DeviceRegistry registry;
    private final AutoCommandGate gate;
    private final RepositionExecutor executor;

    public CloudFleetCommandSink(DeviceRegistry registry, AutoCommandGate gate,
                                 RepositionExecutor executor) {
        this.registry = registry;
        this.gate = gate;
        this.executor = executor;
    }

    @Override
    public boolean reposition(int droneId, double targetLat, double targetLon, double targetAlt,
                              String missionRef) {
        DroneSnapshot snap = registry.get(droneId);
        if (snap == null || !snap.online) {
            log.info("fleet deploy skipped (offline/unknown): plan={} sysid={}",
                    missionRef, droneId);
            return false;
        }
        // 仅空中机：未解锁（在地面/停机）不接受部署请求
        if (!snap.armed || !(snap.relativeAlt > 0)) {
            log.info("fleet deploy skipped (not airborne): plan={} sysid={} armed={} alt={}",
                    missionRef, droneId, snap.armed, snap.relativeAlt);
            return false;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("lat", targetLat);
        params.put("lon", targetLon);
        params.put("alt", targetAlt);
        if (missionRef != null) {
            params.put("missionRef", missionRef);
        }
        Integer tenantId = registry.tenantOf(droneId);
        AutoCommandGate.Decision decision = gate.decide(droneId, "FLEET_REPOSITION",
                "emergency-orchestrator", params, tenantId);
        if (decision.isAllowed()) {
            // 逃生阀（require-approval=false）：直接执行
            String failure = executor.perform(droneId, targetLat, targetLon, targetAlt, tenantId);
            if (failure != null) {
                log.warn("fleet deploy failed: plan={} sysid={} reason={}",
                        missionRef, droneId, failure);
                return false;
            }
            log.info("fleet deploy executed (approval gate disabled): plan={} sysid={}",
                    missionRef, droneId);
            return true;
        }
        if (decision.verdict() == AutoCommandGate.Decision.Verdict.QUEUED) {
            log.info("fleet deploy queued for approval: plan={} sysid={} approval={}",
                    missionRef, droneId, decision.approvalId());
            return true;
        }
        log.warn("fleet deploy denied: plan={} sysid={} reason={}",
                missionRef, droneId, decision.reason());
        return false;
    }

    @Override
    public void recordPayload(int droneId, int cellType, int relayRole, int txPower,
                              String missionRef) {
        // 仅台账记录：不产生任何飞控命令（真链路为后续 PR）
        log.info("fleet payload (record-only): plan={} sysid={} cell={} relay={} txPower={}dBm",
                missionRef, droneId, cellType, relayRole, txPower);
    }
}
