package io.aerofleet.cloud.license;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * License 并发机队上限执行点。
 *
 * <p>{@link LicenseInfo#getMaxConcurrentDrones()} 从签发面就存在，但此前没有执行点：
 * 客户把上限写成 3 也能同时派 30 架。限制放在<b>任务下发入口</b>而不是遥测/注册入口——
 * 超限时仍然要能看见、能控制已在空的飞机，绝不能在注册层丢弃遥测（安全底线）。
 *
 * <p>当前接入的入口：
 * <ul>
 *   <li>{@code POST /api/v1/autodispatch/trigger}：本次请求的 {@code droneCount}；</li>
 *   <li>{@code POST /api/v1/orch/plans}：计划的 {@code resourcePool} 机数。</li>
 * </ul>
 * 未来新增“一次任务 N 架”的入口必须调用本类；单机命令不占并发额度。
 *
 * <p>{@code aerofleet.license.enabled=false} 或 {@code maxConcurrentDrones<=0} 时无限制。
 */
@Component
public class LicenseCapacityGuard {

    private final LicenseService licenseService;
    private final boolean enabled;

    public LicenseCapacityGuard(LicenseService licenseService,
                                @Value("${aerofleet.license.enabled:false}") boolean enabled) {
        this.licenseService = licenseService;
        this.enabled = enabled;
    }

    /**
     * 校验一次任务计划使用的并发机数。
     *
     * @param requestedDrones 本次任务计划占用的无人机数；{@code <=0} 视为未指定/不占用
     * @throws CapacityExceededException 超过 License 上限
     */
    public void ensureConcurrentDronesAllowed(int requestedDrones) {
        if (!enabled || requestedDrones <= 0) {
            return;
        }
        LicenseInfo info = licenseService.getLicenseInfo();
        if (info == null) {
            return; // 有效期/激活由 LicenseInterceptor 统一拒绝；这里不重复判
        }
        int max = info.getMaxConcurrentDrones();
        if (max > 0 && requestedDrones > max) {
            throw new CapacityExceededException(
                    "License maxConcurrentDrones=" + max
                            + "，本次任务请求 " + requestedDrones + " 架");
        }
    }

    /**
     * 校验注册设备是否还有 License 名额。
     *
     * @param alreadyRegistered 当前已登记设备数
     * @param adding            本次新增设备数（通常 1）
     * @throws CapacityExceededException 超过 {@code maxDevices}
     */
    public void ensureDeviceSlotsAvailable(int alreadyRegistered, int adding) {
        if (!enabled || adding <= 0) {
            return;
        }
        LicenseInfo info = licenseService.getLicenseInfo();
        if (info == null) {
            return;
        }
        int max = info.getMaxDevices();
        if (max > 0 && alreadyRegistered + adding > max) {
            throw new CapacityExceededException(
                    "License maxDevices=" + max + "，当前已登记 " + alreadyRegistered
                            + " 台，本次新增 " + adding + " 台");
        }
    }

    /** 并发机队超过 License 上限（映射为 HTTP 429）。 */
    public static class CapacityExceededException extends RuntimeException {
        public CapacityExceededException(String message) {
            super(message);
        }
    }
}
