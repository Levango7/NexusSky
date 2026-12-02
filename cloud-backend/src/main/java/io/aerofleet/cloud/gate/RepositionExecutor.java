package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.mavlink.enums.MavEnums;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * 位置变更执行器（PR3b-3 抽自 {@link ApprovedCommandDispatcher}）。
 * <p>
 * 统一「把一架飞机送到目标点」的 fail-closed 执行前复核与下发，供两类调用方复用：
 * <ul>
 *   <li>{@link ApprovedCommandDispatcher}：人工批准后的异步执行（申请单里的坐标）；</li>
 *   <li>{@code CloudFleetCommandSink}：逃生阀 {@code require-approval=false} 时的直接执行。</li>
 * </ul>
 * 复核顺序：设备租户 == 期望租户 → 在线 → armed → 目标有限性/范围 → GUIDED 可达 →
 * DO_REPOSITION 必须返回 ACCEPTED。
 * <p>
 * 返回失败原因字符串而不抛异常（调用方负责回写 FAILED/日志）；本类不发审批、不做策略判断。
 */
@Component
public class RepositionExecutor {

    private final DeviceRegistry registry;
    private final DroneCommandService commands;

    public RepositionExecutor(DeviceRegistry registry, DroneCommandService commands) {
        this.registry = registry;
        this.commands = commands;
    }

    /**
     * 执行一次位置变更。
     *
     * @param sysid          目标飞机
     * @param lat            目标纬度（度）
     * @param lon            目标经度（度）
     * @param alt            目标相对高度（m）
     * @param expectedTenant 期望租户（申请单/调用方认定的设备归属；null=未归属）
     * @return null=成功；否则失败原因
     */
    public String perform(int sysid, double lat, double lon, double alt, Integer expectedTenant) {
        try {
            Integer deviceTenant = registry.tenantOf(sysid);
            if (!Objects.equals(deviceTenant, expectedTenant)) {
                return "TENANT_MISMATCH: device=" + deviceTenant
                        + " expected=" + expectedTenant;
            }
            DroneSnapshot snap = registry.get(sysid);
            if (snap == null || !snap.online) {
                return "DRONE_OFFLINE";
            }
            if (!snap.armed) {
                return "NOT_ARMED";
            }
            if (!Double.isFinite(lat) || !Double.isFinite(lon) || !Double.isFinite(alt)
                    || Math.abs(lat) > 85.0 || Math.abs(lon) > 180.0 || alt <= 0) {
                return "INVALID_TARGET: lat=" + lat + " lon=" + lon + " alt=" + alt;
            }
            // ArduPilot AUTO 下 DO_REPOSITION 会被拒：先确保 GUIDED（失败不重定位）
            if (!commands.ensureGuided(sysid)) {
                return "GUIDED_SWITCH_FAILED";
            }
            int result = commands.command(sysid, MavEnums.MAV_CMD_DO_REPOSITION,
                    0, 0, 0, 0, (float) lat, (float) lon, (float) alt);
            if (result != MavEnums.MAV_RESULT_ACCEPTED) {
                // 围栏 DENY 返回非零且不抛异常：不得记成"避让成功"
                return "DO_REPOSITION rejected: MAV_RESULT=" + result;
            }
            return null;
        } catch (Exception e) {
            return "EXECUTION_ERROR: " + e.getMessage();
        }
    }
}
