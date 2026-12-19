package io.aerofleet.cloud.mission.emergency;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 空地协同写请求 DTO。
 *
 * <p>三个写端点此前收裸 {@code Map<String,Object>}：缺字段靠 {@code str()/num*()}
 * 兜底，坐标范围在控制器里手写校验。改 DTO 后类型与范围统一走 400 信封；
 * 缺省值语义（eventType=CUSTOM、severity=WARN、targetType 非法回退 UNKNOWN 等）由控制器保留。
 */
public final class AirGroundRequests {

    private AirGroundRequests() {
    }

    /** 安防报警触发无人机侦察。eventId 缺省时由服务端生成 UUID。 */
    public record Recon(
            @Size(max = 64, message = "eventId must be <= 64 chars")
            String eventId,

            @Size(max = 128, message = "sourceDeviceId must be <= 128 chars")
            String sourceDeviceId,

            @Size(max = 128, message = "sourceDeviceName must be <= 128 chars")
            String sourceDeviceName,

            @Size(max = 32, message = "eventType must be <= 32 chars")
            String eventType,

            @Size(max = 32, message = "severity must be <= 32 chars")
            String severity,

            @Size(max = 2000, message = "description must be <= 2000 chars")
            String description,

            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon,

            Double alt,

            Long timestampMs) {
    }

    /** 无人机目标触发 PTZ 联动追踪。 */
    public record PtzTrack(
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon,

            Double alt,

            @Size(max = 32, message = "targetType must be <= 32 chars")
            String targetType,

            @DecimalMin(value = "0.0", message = "confidence must be >= 0")
            @DecimalMax(value = "1.0", message = "confidence must be <= 1")
            Double confidence,

            Integer sourceSysid) {
    }

    /** 启动空地协同指挥六阶段流程。 */
    public record Start(
            @NotBlank(message = "alarmEventId is required")
            @Size(max = 128, message = "alarmEventId must be <= 128 chars")
            String alarmEventId) {
    }
}
