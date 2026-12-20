package io.aerofleet.cloud.api.controller;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 硬件数据（雷达/动力）配置写请求 DTO（FR-24 / FR-26）。
 *
 * <p>此前两个写端点收裸 {@code Map<String,Object>}：缺字段由 {@code num()/str()}
 * 抛 IllegalArgumentException，类型错时在控制器才暴露。改 DTO 后缺字段与范围
 * 统一走 400 信封；{@code mode} 的枚举合法性仍由控制器给出明确 400 文案。
 */
public final class HardwareRequests {

    private HardwareRequests() {
    }

    /** 雷达扫描配置。sysid 为 MAVLink u8（1~255）。 */
    public record RadarConfig(
            @NotNull(message = "sysid is required")
            @Min(value = 1, message = "sysid must be in [1, 255]")
            @Max(value = 255, message = "sysid must be in [1, 255]")
            Integer sysid,

            @NotBlank(message = "mode is required")
            @Size(max = 32, message = "mode must be <= 32 chars")
            String mode,

            @NotNull(message = "azimCenter is required") Double azimCenter,
            @NotNull(message = "azimWidth is required") Double azimWidth,
            @NotNull(message = "elevCenter is required") Double elevCenter,
            @NotNull(message = "beamWidth is required") Double beamWidth,
            @NotNull(message = "range is required") Double range,
            @NotNull(message = "scanPeriodMs is required") Integer scanPeriodMs,

            Boolean enabled) {
    }

    /** 动力（旋翼）配置。 */
    public record RotorConfig(
            @NotNull(message = "sysid is required") Integer sysid,
            @NotNull(message = "rotorCount is required") Integer rotorCount,
            @NotNull(message = "diameter is required") Double diameter,
            @NotNull(message = "pitch is required") Double pitch,
            @NotNull(message = "maxRpm is required") Double maxRpm,
            @NotNull(message = "airDensity is required") Double airDensity) {
    }
}
