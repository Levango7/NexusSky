package io.aerofleet.cloud.geofence;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 电子围栏区域写请求 DTO。
 *
 * <p>创建/更新共用同一请求形状：{@code type=CIRCLE} 用 centerLat/centerLon/radiusM，
 * {@code type=POLYGON} 用 points（至少 3 个点）。{@code id} 可空——创建时由控制器
 * 要求必填，更新时强制以路径 id 为准（与旧行为一致）。
 */
public final class GeofenceRequests {

    private GeofenceRequests() {
    }

    /** 多边形顶点。 */
    public record GeoPoint(
            @NotNull(message = "lat is required")
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @NotNull(message = "lon is required")
            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon) {
    }

    /** 围栏区域请求体。 */
    public record Zone(
            Integer id,

            @NotBlank(message = "name is required")
            @Size(max = 128, message = "name must be <= 128 chars")
            String name,

            @NotBlank(message = "type is required (CIRCLE or POLYGON)")
            @Size(max = 16, message = "type must be <= 16 chars")
            String type,

            @DecimalMin(value = "-90.0", message = "centerLat must be >= -90")
            @DecimalMax(value = "90.0", message = "centerLat must be <= 90")
            Double centerLat,

            @DecimalMin(value = "-180.0", message = "centerLon must be >= -180")
            @DecimalMax(value = "180.0", message = "centerLon must be <= 180")
            Double centerLon,

            @Positive(message = "radiusM must be > 0")
            Double radiusM,

            @Size(min = 3, message = "polygon requires at least 3 points")
            List<@Valid GeoPoint> points,

            @Size(max = 32, message = "action must be <= 32 chars")
            String action,

            Boolean enabled,

            @Size(max = 32, message = "fenceType must be <= 32 chars")
            String fenceType,

            Integer proximityBufferM) {
    }
}
