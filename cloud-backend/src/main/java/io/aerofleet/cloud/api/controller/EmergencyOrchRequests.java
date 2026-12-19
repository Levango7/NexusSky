package io.aerofleet.cloud.api.controller;

import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 应急任务编排写请求 DTO（M9，FR-30）。
 *
 * <p>四个写端点此前收裸 {@code Map<String,Object>}，类型错靠 {@code numInt/numLong}
 * 转成 BadRequest；缺字段在控制器里写默认值。改 DTO 后类型由 Jackson 统一拒绝为 400，
 * 字段缺省值语义保持不变。
 */
public final class EmergencyOrchRequests {

    private EmergencyOrchRequests() {
    }

    /**
     * 启动编排 / 按预设场景启动。
     *
     * <p>两处缺省值不同（radius：自定义启动=1000，预设启动=0），因此这里全部可空，
     * 由控制器按端点选择默认值。
     */
    public record Start(
            Integer scenarioType,
            Integer centerLat,
            Integer centerLon,
            Integer radius,
            List<@Positive(message = "droneIds must be positive") Integer> droneIds) {
    }

    /** 重规划。 */
    public record Replan(
            @Size(max = 2000, message = "reason must be <= 2000 chars")
            String reason) {
    }

    /** 调整任务优先级。 */
    public record AdjustPriority(
            Long taskId,
            Integer priority,

            @Size(max = 2000, message = "reason must be <= 2000 chars")
            String reason) {
    }
}
