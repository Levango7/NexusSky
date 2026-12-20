package io.aerofleet.cloud.route;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 行业航线模板写请求 DTO（F3 + P1-8 缺陷复检）。
 *
 * <p>/generate 的 towers/polygon/line 结构此前用裸 Map + instanceof 手写解析；
 * 改 DTO 后结构由 Jackson 绑定并按字段名返回 400。业务几何约束（非空塔、
 * 多边形 ≥3 点、线 ≥2 点）仍由 {@link RouteGenerator} 校验并映射为 400。
 */
public final class RouteTemplateRequests {

    private RouteTemplateRequests() {
    }

    /** 杆塔：towerNo 可空；lat/lon 必填。 */
    public record Tower(
            @Size(max = 64, message = "towerNo must be <= 64 chars")
            String towerNo,

            @NotNull(message = "lat is required") Double lat,
            @NotNull(message = "lon is required") Double lon) {
    }

    /** 航线模板生成请求（按 type 使用 towers 或 polygon/line）。 */
    public record Generate(
            @NotBlank(message = "missing field 'type' (tower|solar|pipeline|shoreline)")
            @Size(max = 16, message = "type must be <= 16 chars")
            String type,

            List<@NotNull(message = "towers[] must be objects") @Valid Tower> towers,
            List<List<Double>> polygon,
            List<List<Double>> line,

            Double altM,
            Double orbitRadiusM,
            Integer orbitPoints,
            Double hoverSec,
            Double lineSpacingM,
            Double directionDeg,
            Double stepM,
            Double offsetM) {
    }

    /** 缺陷复检航线请求（towerNos / workOrderId 至少给一个，由服务校验）。 */
    public record DefectRecheck(
            List<String> towerNos,
            Long workOrderId,
            Double altM,
            Double orbitRadiusM,
            Integer orbitPoints,
            Double hoverSec) {
    }
}
