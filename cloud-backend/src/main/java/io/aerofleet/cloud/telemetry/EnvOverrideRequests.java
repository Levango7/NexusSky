package io.aerofleet.cloud.telemetry;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 环境参数远程覆写写请求 DTO（MAV_CMD 30080-30082）。
 *
 * <p>此前三个端点收 {@code Map<String, Number>}，缺字段靠手写 {@code required()}
 * 循环检查。改 DTO 后缺字段与范围越界统一走 400 信封；控制器保留同样的范围/交叉
 * 校验，以便直接调用（非 HTTP）路径仍抛 {@code BadRequestException}。
 */
public final class EnvOverrideRequests {

    private EnvOverrideRequests() {
    }

    /** 风场覆写：speedMps ∈ [0,50]，directionDeg ∈ [0,360)。 */
    public record Wind(
            @NotNull(message = "speedMps is required")
            @DecimalMin(value = "0.0", message = "speedMps must be >= 0")
            @DecimalMax(value = "50.0", message = "speedMps must be <= 50")
            Double speedMps,

            @NotNull(message = "directionDeg is required")
            @DecimalMin(value = "0.0", message = "directionDeg must be >= 0")
            @DecimalMax(value = "360.0", inclusive = false,
                    message = "directionDeg must be < 360")
            Double directionDeg) {
    }

    /** 天气覆写：weatherCode ∈ [0,4]，rainRate ∈ [0,255]。 */
    public record Weather(
            @NotNull(message = "weatherCode is required")
            @Min(value = 0, message = "weatherCode must be >= 0")
            @Max(value = 4, message = "weatherCode must be <= 4")
            Integer weatherCode,

            @NotNull(message = "rainRate is required")
            @Min(value = 0, message = "rainRate must be >= 0")
            @Max(value = 255, message = "rainRate must be <= 255")
            Integer rainRate) {
    }

    /** 告警阈值覆写：两者非负且 windWarnMps < windCritMps（交叉校验在控制器）。 */
    public record Thresholds(
            @NotNull(message = "windWarnMps is required")
            @DecimalMin(value = "0.0", message = "windWarnMps must be >= 0")
            Double windWarnMps,

            @NotNull(message = "windCritMps is required")
            @DecimalMin(value = "0.0", message = "windCritMps must be >= 0")
            Double windCritMps) {
    }
}
