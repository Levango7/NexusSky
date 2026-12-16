package io.aerofleet.cloud.dock;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 机巢注册请求体。
 * <p>
 * 此前是裸 {@code Map<String,Object>}：缺字段时把 null 一路写进实体，
 * 类型不对时在 controller 里静默变成 null（{@code str()/num()} 的兜底），
 * 直到 DB 的非空约束才炸成 500。改为 DTO 后由 Bean Validation 统一出 400。
 * <p>
 * {@code maxDevices} 式的容量校验不在这里——那是 License 的职责。
 *
 * @param name       机巢显示名（必填）
 * @param sn         机巢序列号（必填、全局唯一，由服务层查重）
 * @param model      型号（可空；旧客户端可能不传）
 * @param lat        纬度（可空，范围 -90..90）
 * @param lon        经度（可空，范围 -180..180）
 * @param droneSysid 托管机 sysid（可空；服务层校验归属）
 */
public record DockRegisterRequest(
        @NotBlank(message = "name is required")
        @Size(max = 64, message = "name must be <= 64 chars")
        String name,

        @NotBlank(message = "sn is required")
        @Size(max = 64, message = "sn must be <= 64 chars")
        String sn,

        @Size(max = 64, message = "model must be <= 64 chars")
        String model,

        @DecimalMin(value = "-90.0", message = "lat must be >= -90")
        @DecimalMax(value = "90.0", message = "lat must be <= 90")
        Double lat,

        @DecimalMin(value = "-180.0", message = "lon must be >= -180")
        @DecimalMax(value = "180.0", message = "lon must be <= 180")
        Double lon,

        @Positive(message = "droneSysid must be positive")
        Integer droneSysid) {
}
