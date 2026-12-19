package io.aerofleet.cloud.defect;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 缺陷 / 工单写请求 DTO。
 *
 * <p>这五个端点此前收裸 {@code Map<String,Object>}，靠手工 {@code instanceof} 与
 * {@code str()/num()} 兜底；类型错会在控制器里变成 400 文案不统一，缺字段在
 * service 里才炸。改 DTO + Bean Validation 后统一走 400 信封。
 */
public final class DefectRequests {

    private DefectRequests() {
    }

    /** 手工登记缺陷。 */
    public record CreateDefect(
            @NotBlank(message = "kind is required")
            @Size(max = 64, message = "kind must be <= 64 chars")
            String kind,

            @NotNull(message = "lat is required")
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @NotNull(message = "lon is required")
            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon,

            @DecimalMin(value = "0.0", message = "confidence must be >= 0")
            @DecimalMax(value = "1.0", message = "confidence must be <= 1")
            Double confidence,

            @Size(max = 64, message = "towerNo must be <= 64 chars") String towerNo,
            @Size(max = 1024, message = "note must be <= 1024 chars") String note) {
    }

    /** 缺陷状态裁决（OPEN/CONFIRMED/DISMISSED/RECTIFIED；RECTIFIED 的 note 由 service 校验）。 */
    public record SetStatus(
            @NotBlank(message = "status is required")
            @Size(max = 32, message = "status must be <= 32 chars")
            String status,
            @Size(max = 1024, message = "note must be <= 1024 chars") String note) {
    }

    /** 创建工单（一次聚合多个缺陷）。 */
    public record CreateWorkOrder(
            @Size(max = 128, message = "title must be <= 128 chars") String title,
            @Size(max = 1024, message = "note must be <= 1024 chars") String note,
            @NotEmpty(message = "defectIds must not be empty")
            List<@Positive(message = "defectIds must be positive") Long> defectIds) {
    }

    /** 工单流转 action=dispatch/start/resolve/cancel。 */
    public record Transition(
            @NotBlank(message = "action is required")
            @Size(max = 32, message = "action must be <= 32 chars")
            String action,
            @Size(max = 1024, message = "note must be <= 1024 chars") String note) {
    }

    /** 复检（智能诊断闭环）：对指定飞机拍一张比对。 */
    public record Verify(
            @NotNull(message = "sysid is required")
            @Positive(message = "sysid must be positive")
            Integer sysid) {
    }
}
