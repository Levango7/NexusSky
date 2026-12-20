package io.aerofleet.cloud.uspace;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

/**
 * U-space 飞行授权写请求 DTO。
 *
 * <p>此前收裸 {@code Map<String,Object>} 并用 instanceof Number 校验。
 * 改 DTO 后类型/范围由 Bean Validation 统一 400；控制器保留同样的
 * 缺字段/范围判断，保证直接调用路径的响应形状不变。
 */
public final class UspaceRequests {

    private UspaceRequests() {
    }

    /** 飞行授权查询：lat/lon 必填且范围合法，uasId 可选。 */
    public record FlightAuthorization(
            @NotNull(message = "missing fields: lat, lon")
            @DecimalMin(value = "-90.0", message = "lat/lon out of range")
            @DecimalMax(value = "90.0", message = "lat/lon out of range")
            Double lat,

            @NotNull(message = "missing fields: lat, lon")
            @DecimalMin(value = "-180.0", message = "lat/lon out of range")
            @DecimalMax(value = "180.0", message = "lat/lon out of range")
            Double lon,

            String uasId) {
    }
}
