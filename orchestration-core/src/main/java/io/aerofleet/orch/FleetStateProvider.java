package io.aerofleet.orch;

import java.util.List;

/**
 * 机队状态端口（M9 编排引擎 ↔ 宿主机队数据源）。
 * <p>
 * 编排引擎只认识 {@link DroneInfo}（id/电量/位置/基站类型），不依赖任何仿真或云端类型。
 * 宿主（cloud-backend / drone-sim）通过本接口把真实机队快照注入覆盖规划，
 * 取代引擎内置的「电量 100%、位置=灾区中心」占位默认值。
 * <p>
 * 实现约定：
 * <ul>
 *   <li>必须按 plan 的租户边界过滤（不得返回其他租户的机队）；</li>
 *   <li>返回的 ID 集合应是请求集合的子集——未知/不可用 ID 直接省略；</li>
 *   <li>可能被后台线程调用（非 HTTP 线程），实现须线程安全；</li>
 *   <li>返回空列表表示「当前无可用机队」，引擎回退到默认占位值（不中断编排）。</li>
 * </ul>
 */
@FunctionalInterface
public interface FleetStateProvider {

    /**
     * 获取参与编排的无人机当前状态。
     *
     * @param droneIds plan 声明的参与无人机 ID 列表
     * @return 可用无人机状态列表（可为空，不得为 null）
     */
    List<DroneInfo> snapshot(List<Integer> droneIds);
}
