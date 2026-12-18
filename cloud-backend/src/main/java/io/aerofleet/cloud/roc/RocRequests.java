package io.aerofleet.cloud.roc;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * ROC 席位 / 批量指令 / 警情写请求 DTO。
 *
 * <p>此前五个写端点收裸 {@code Map}：字段类型用 {@code instanceof} 手判，缺字段/错类型
 * 在服务层才炸。改为 DTO 后由 Bean Validation 统一出 400；批量指令保持“逐机结果”
 * 语义（未知 action 仍是每机 failed，而非整请求 400）。
 */
public final class RocRequests {

    private RocRequests() {
    }

    /** 创建席位。 */
    public record CreateSeat(
            @NotBlank(message = "operatorName is required")
            @Size(max = 64, message = "operatorName must be <= 64 chars")
            String operatorName) {
    }

    /** 绑定席位机队（可传空列表清空）。 */
    public record BindFleet(
            List<@Positive(message = "sysids must be positive") Integer> sysids) {
    }

    /** 席位批量指令：action=arm/takeoff/rtl/land，sysids 为可选覆盖（缺省=席位已绑机队）。 */
    public record BatchCommand(
            @NotBlank(message = "action is required")
            @Size(max = 32, message = "action must be <= 32 chars")
            String action,
            List<@Positive(message = "sysids must be positive") Integer> sysids) {
    }

    /** 上报警情。 */
    public record ReportIncident(
            @NotNull(message = "lat is required")
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @NotNull(message = "lon is required")
            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon,

            @NotBlank(message = "priority is required")
            @Size(max = 16, message = "priority must be <= 16 chars")
            String priority,

            @Size(max = 512, message = "description must be <= 512 chars")
            String description) {
    }

    /** 派飞警情（holdSec 缺省 30）。 */
    public record Dispatch(
            @Positive(message = "holdSec must be positive") Double holdSec) {
    }
}
