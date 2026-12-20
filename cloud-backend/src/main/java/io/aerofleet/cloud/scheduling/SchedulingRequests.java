package io.aerofleet.cloud.scheduling;

import jakarta.validation.constraints.NotNull;

/**
 * 集群调度写请求 DTO。
 *
 * <p>冲突检测与 4D 空域预约此前收 {@code Map<String, Number>}：缺字段靠手写
 * required 循环检查。改 DTO 后缺字段统一走 400 信封，类型错由 Jackson 拒绝。
 */
public final class SchedulingRequests {

    private SchedulingRequests() {
    }

    /** 4D 冲突检测：两架飞机的位置/速度/航向。 */
    public record ConflictCheck(
            @NotNull(message = "lat1 is required") Double lat1,
            @NotNull(message = "lon1 is required") Double lon1,
            @NotNull(message = "alt1 is required") Double alt1,
            @NotNull(message = "v1 is required") Double v1,
            @NotNull(message = "h1 is required") Double h1,
            @NotNull(message = "lat2 is required") Double lat2,
            @NotNull(message = "lon2 is required") Double lon2,
            @NotNull(message = "alt2 is required") Double alt2,
            @NotNull(message = "v2 is required") Double v2,
            @NotNull(message = "h2 is required") Double h2) {
    }

    /** 提交 4D 空域预约（时间-空间区块）。 */
    public record Reservation(
            @NotNull(message = "sysid is required") Integer sysid,
            @NotNull(message = "lat is required") Double lat,
            @NotNull(message = "lon is required") Double lon,
            @NotNull(message = "alt is required") Double alt,
            @NotNull(message = "startTime is required") Double startTime,
            @NotNull(message = "endTime is required") Double endTime,
            @NotNull(message = "radius is required") Double radius) {
    }
}
