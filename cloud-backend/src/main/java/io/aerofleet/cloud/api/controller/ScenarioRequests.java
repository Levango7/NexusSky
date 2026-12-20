package io.aerofleet.cloud.api.controller;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * V43 场景注册表写请求 DTO。
 * <p>
 * 此前三个 create 端点收裸 {@code Map<String,Object>}：服务层
 * {@code ((Number) require(body,"floor")).intValue()} 之类的强转在字段缺失/类型错时
 * 会抛 ClassCastException → 500。这里把必填与范围校验前移到 Bean Validation，
 * 统一走 400；{@link #toMap()} 保留服务层既有的 Map 入参契约（服务测试不动）。
 */
public final class ScenarioRequests {

    private ScenarioRequests() {
    }

    /** 阳台落点。 */
    public record BalconyDropPoint(
            @NotBlank(message = "buildingId is required")
            @Size(max = 64, message = "buildingId must be <= 64 chars")
            String buildingId,

            @NotNull(message = "floor is required")
            @Min(value = 0, message = "floor must be >= 0")
            Integer floor,

            @NotNull(message = "lat is required")
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @NotNull(message = "lon is required")
            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180")
            Double lon,

            @NotNull(message = "altM is required")
            Double altM,

            @Positive(message = "maxPayloadKg must be positive")
            Double maxPayloadKg,

            @Positive(message = "allowedFromMs must be positive")
            Long allowedFromMs,

            @Positive(message = "allowedToMs must be positive")
            Long allowedToMs,

            String status) {

        public Map<String, Object> toMap() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("buildingId", buildingId);
            body.put("floor", floor);
            body.put("lat", lat);
            body.put("lon", lon);
            body.put("altM", altM);
            body.put("maxPayloadKg", maxPayloadKg);
            body.put("allowedFromMs", allowedFromMs);
            body.put("allowedToMs", allowedToMs);
            body.put("status", status);
            return body;
        }
    }

    /** 农资流水。 */
    public record AgriSupply(
            @NotBlank(message = "supplyType is required") String supplyType,
            @NotBlank(message = "action is required") String action,
            @NotNull(message = "quantity is required") Double quantity,
            @NotBlank(message = "unit is required") String unit,
            String taskId,
            Integer sysid,
            Double balanceAfter,
            String operator) {

        public Map<String, Object> toMap() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("supplyType", supplyType);
            body.put("action", action);
            body.put("quantity", quantity);
            body.put("unit", unit);
            body.put("taskId", taskId);
            body.put("sysid", sysid);
            body.put("balanceAfter", balanceAfter);
            body.put("operator", operator);
            return body;
        }
    }

    /** 应急节点角色。 */
    public record EmergencyRole(
            @NotNull(message = "sysid is required")
            @Positive(message = "sysid must be positive")
            Integer sysid,

            @NotBlank(message = "role is required") String role,
            String planId,
            String taskId,
            Long linkBudgetMs,
            Integer seq,
            String status) {

        public Map<String, Object> toMap() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("sysid", sysid);
            body.put("role", role);
            body.put("planId", planId);
            body.put("taskId", taskId);
            body.put("linkBudgetMs", linkBudgetMs);
            body.put("seq", seq);
            body.put("status", status);
            return body;
        }
    }

    /**
     * 阳台落点部分更新：全字段可空，{@link #toMap()} 只输出非 null 字段——
     * 服务层按 {@code body.containsKey} 拼 SET 子句，绝不能把未提供的字段写成 NULL。
     */
    public record BalconyDropPointUpdate(
            @Size(max = 64, message = "buildingId must be <= 64 chars") String buildingId,
            @Min(value = 0, message = "floor must be >= 0") Integer floor,
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90") Double lat,
            @DecimalMin(value = "-180.0", message = "lon must be >= -180")
            @DecimalMax(value = "180.0", message = "lon must be <= 180") Double lon,
            Double altM,
            @Positive(message = "maxPayloadKg must be positive") Double maxPayloadKg,
            @Positive(message = "allowedFromMs must be positive") Long allowedFromMs,
            @Positive(message = "allowedToMs must be positive") Long allowedToMs,
            @Size(max = 32, message = "status must be <= 32 chars") String status) {

        public Map<String, Object> toMap() {
            Map<String, Object> body = new LinkedHashMap<>();
            putIfPresent(body, "buildingId", buildingId);
            putIfPresent(body, "floor", floor);
            putIfPresent(body, "lat", lat);
            putIfPresent(body, "lon", lon);
            putIfPresent(body, "altM", altM);
            putIfPresent(body, "maxPayloadKg", maxPayloadKg);
            putIfPresent(body, "allowedFromMs", allowedFromMs);
            putIfPresent(body, "allowedToMs", allowedToMs);
            putIfPresent(body, "status", status);
            return body;
        }
    }

    /** 农资流水部分更新：全字段可空，toMap 只输出非 null 字段。 */
    public record AgriSupplyUpdate(
            @Size(max = 64, message = "supplyType must be <= 64 chars") String supplyType,
            @Size(max = 64, message = "action must be <= 64 chars") String action,
            Double quantity,
            @Size(max = 32, message = "unit must be <= 32 chars") String unit,
            String taskId,
            Integer sysid,
            Double balanceAfter,
            String operator) {

        public Map<String, Object> toMap() {
            Map<String, Object> body = new LinkedHashMap<>();
            putIfPresent(body, "supplyType", supplyType);
            putIfPresent(body, "action", action);
            putIfPresent(body, "quantity", quantity);
            putIfPresent(body, "unit", unit);
            putIfPresent(body, "taskId", taskId);
            putIfPresent(body, "sysid", sysid);
            putIfPresent(body, "balanceAfter", balanceAfter);
            putIfPresent(body, "operator", operator);
            return body;
        }
    }

    /** 应急节点角色部分更新：全字段可空，toMap 只输出非 null 字段。 */
    public record EmergencyRoleUpdate(
            @Positive(message = "sysid must be positive") Integer sysid,
            @Size(max = 64, message = "role must be <= 64 chars") String role,
            String planId,
            String taskId,
            Long linkBudgetMs,
            Integer seq,
            @Size(max = 32, message = "status must be <= 32 chars") String status) {

        public Map<String, Object> toMap() {
            Map<String, Object> body = new LinkedHashMap<>();
            putIfPresent(body, "sysid", sysid);
            putIfPresent(body, "role", role);
            putIfPresent(body, "planId", planId);
            putIfPresent(body, "taskId", taskId);
            putIfPresent(body, "linkBudgetMs", linkBudgetMs);
            putIfPresent(body, "seq", seq);
            putIfPresent(body, "status", status);
            return body;
        }
    }

    private static void putIfPresent(Map<String, Object> body, String key, Object value) {
        if (value != null) {
            body.put(key, value);
        }
    }
}
