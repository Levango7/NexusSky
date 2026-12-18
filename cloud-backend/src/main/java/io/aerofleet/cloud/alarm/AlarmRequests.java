package io.aerofleet.cloud.alarm;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 报警事件 / 联动规则 / 批量确认的请求 DTO。
 *
 * <p>此前四个写端点收裸 {@code Map<String,Object>}，缺字段靠 {@code str()/num()}
 * 静默默认。改为 DTO 后：
 * <ul>
 *   <li>字段缺失仍走原有默认值（保持设备侧兼容）；</li>
 *   <li>提供了字段但类型/范围非法 → Bean Validation 400，而不是写进事件/规则里；</li>
 *   <li>批量确认的 {@code eventIds} 由 {@code @NotEmpty} + {@code List<@NotBlank>} 统一拦截。</li>
 * </ul>
 */
public final class AlarmRequests {

    private AlarmRequests() {
    }

    /** 接收报警事件。字段都可选：设备侧历史 payload 只带部分字段。 */
    public record Event(
            @Size(max = 64, message = "id must be <= 64 chars") String id,
            @Size(max = 128, message = "sourceDeviceId must be <= 128 chars")
            String sourceDeviceId,
            @Size(max = 128, message = "sourceDeviceName must be <= 128 chars")
            String sourceDeviceName,
            @Size(max = 32, message = "eventType must be <= 32 chars") String eventType,
            @Size(max = 16, message = "severity must be <= 16 chars") String severity,
            @Size(max = 1024, message = "description must be <= 1024 chars")
            String description,
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,
            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon,
            Double alt,
            @Positive(message = "timestampMs must be positive") Long timestampMs) {
    }

    /** 批量确认报警。 */
    public record AckBatch(
            @NotEmpty(message = "eventIds must not be empty")
            List<@NotBlank(message = "eventIds must not contain blank ids") String> eventIds) {
    }

    /** 创建/更新联动规则。 */
    public record Rule(
            @Size(max = 64, message = "id must be <= 64 chars") String id,
            @Size(max = 128, message = "name must be <= 128 chars") String name,
            Boolean enabled,
            @Size(max = 32, message = "matchEventType must be <= 32 chars")
            String matchEventType,
            @Size(max = 16, message = "matchSeverity must be <= 16 chars")
            String matchSeverity,
            List<String> matchDeviceIds,
            @Size(max = 32, message = "actionType must be <= 32 chars") String actionType,
            @Min(value = 1, message = "droneCount must be >= 1") Integer droneCount,
            @DecimalMin(value = "-90.0", message = "targetLat must be >= -90")
            @DecimalMax(value = "90.0", message = "targetLat must be <= 90")
            Double targetLat,
            @DecimalMin(value = "-180.0", message = "targetLon must be >= -180")
            @DecimalMax(value = "180.0", message = "targetLon must be <= 180")
            Double targetLon,
            @Positive(message = "targetRadiusM must be positive") Double targetRadiusM,
            @Positive(message = "altitudeM must be positive") Double altitudeM,
            String taskTemplate) {
    }
}
