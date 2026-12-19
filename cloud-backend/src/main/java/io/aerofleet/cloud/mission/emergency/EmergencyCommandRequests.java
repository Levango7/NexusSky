package io.aerofleet.cloud.mission.emergency;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 应急指挥工作流写请求 DTO。
 *
 * <p>六个写端点此前收裸 {@code Map<String,Object>}：缺字段靠 {@code str()/numInt()/
 * numDouble()} 兜底，类型错时才在控制器里抛 BadRequest。改 DTO + Bean Validation 后
 * 类型与范围统一走 400 信封；字段缺省值（incidentType=其他、severity=INFO、
 * estimatedDurationMin=60、operator=system 等）由控制器保留原语义。
 */
public final class EmergencyCommandRequests {

    private EmergencyCommandRequests() {
    }

    /** 创建指挥命令（接报）。 */
    public record Create(
            @Size(max = 64, message = "incidentType must be <= 64 chars")
            String incidentType,

            @Size(max = 32, message = "severity must be <= 32 chars")
            String severity,

            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon,

            Double alt,

            @Size(max = 4000, message = "description must be <= 4000 chars")
            String description,

            @Size(max = 128, message = "reporterName must be <= 128 chars")
            String reporterName,

            @Size(max = 128, message = "reporterContact must be <= 128 chars")
            String reporterContact) {
    }

    /** 研判。 */
    public record Assess(
            @Size(max = 4000, message = "assessmentResult must be <= 4000 chars")
            String assessmentResult,

            @Size(max = 128, message = "operator must be <= 128 chars")
            String operator) {
    }

    /** 部署。estimatedDurationMin 必须为正数，缺省 60。 */
    public record Deploy(
            @Size(max = 128, message = "planName must be <= 128 chars")
            String planName,

            @Size(max = 64, message = "strategy must be <= 64 chars")
            String strategy,

            @Positive(message = "estimatedDurationMin must be > 0")
            Integer estimatedDurationMin,

            @Size(max = 64, message = "communicationRelay must be <= 64 chars")
            String communicationRelay,

            @Size(max = 128, message = "operator must be <= 128 chars")
            String operator) {
    }

    /** 开始执行。 */
    public record Execute(
            @Size(max = 128, message = "operator must be <= 128 chars")
            String operator) {
    }

    /** 评估。 */
    public record Evaluate(
            @Size(max = 4000, message = "evaluationResult must be <= 4000 chars")
            String evaluationResult,

            @Size(max = 128, message = "operator must be <= 128 chars")
            String operator) {
    }

    /** 总结关闭。 */
    public record Close(
            @Size(max = 4000, message = "summary must be <= 4000 chars")
            String summary,

            @Size(max = 128, message = "operator must be <= 128 chars")
            String operator) {
    }
}
