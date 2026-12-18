package io.aerofleet.cloud.autodispatch;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 自动出警写请求 DTO。
 * <p>
 * 此前 trigger/config 收裸 Map：坐标缺失会静默按 0,0 派机，配置项类型错误会静默忽略。
 * 改为 DTO 后 trigger 的经纬度成为硬必填（0,0 不是合法出警点），配置仍是字段级合并
 * （未提供的字段保留原值），但提供了就必须在合法范围内。
 */
public final class AutoDispatchRequests {

    private AutoDispatchRequests() {
    }

    /** 手动触发自动出警。 */
    public record Trigger(
            @NotNull(message = "lat is required")
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @NotNull(message = "lon is required")
            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon,

            @Size(max = 128, message = "alarmId must be <= 128 chars") String alarmId,
            @Positive(message = "droneCount must be positive") Integer droneCount) {
    }

    /** 更新自动出警配置（字段级合并）。 */
    public record Config(
            Boolean enabled,
            @Min(value = 0, message = "minBatteryPct must be >= 0")
            @Max(value = 100, message = "minBatteryPct must be <= 100")
            Integer minBatteryPct,
            @Positive(message = "maxDispatchDistanceM must be positive")
            Integer maxDispatchDistanceM,
            @Positive(message = "defaultDroneCount must be positive")
            Integer defaultDroneCount,
            @Positive(message = "hoverAltitudeM must be positive")
            Integer hoverAltitudeM,
            @Positive(message = "hoverDurationSec must be positive")
            Integer hoverDurationSec) {
    }
}
