package io.aerofleet.cloud.dock;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 机巢管控写请求 DTO。
 *
 * <p>这五个端点此前收裸 {@code Map<String,Object>}：缺字段时靠手写
 * {@code str()/num()} 静默变成 null，类型错时被兜底吞掉。改 DTO + Bean Validation
 * 后统一走 400 信封；服务层原有的业务校验（归属、状态迁移、cron 语法）保持不变。
 */
public final class DockRequests {

    private DockRequests() {
    }

    /**
     * 管理员改机巢归属。
     *
     * <p>{@code tenantId} 必须显式出现：显式 {@code null} 表示解绑，缺字段是 400。
     * 用 {@link JsonNode} setter 区分「缺字段」与「显式 null」——record 做不到。
     */
    public static final class AssignTenant {
        private boolean tenantIdProvided;
        private String tenantId;

        @JsonSetter("tenantId")
        public void setTenantId(JsonNode node) {
            this.tenantIdProvided = true;
            if (node == null || node.isNull()) {
                this.tenantId = null;
            } else if (node.isNumber() || node.isTextual()) {
                this.tenantId = node.asText();
            } else {
                // 对象/数组/布尔等非法形态留给控制器的数字校验统一拒绝
                this.tenantId = node.toString();
            }
        }

        public boolean tenantIdProvided() {
            return tenantIdProvided;
        }

        public String tenantId() {
            return tenantId;
        }
    }

    /** 机巢命令下发：当前只识别 method。 */
    public record Command(
            @NotBlank(message = "method is required")
            @Size(max = 64, message = "method must be <= 64 chars")
            String method) {
    }

    /** 机巢 OSD 摄取（机巢 → 云）。state 的枚举合法性仍由控制器给出明确 400 文案。 */
    public record Osd(
            @NotBlank(message = "sn is required")
            @Size(max = 64, message = "sn must be <= 64 chars")
            String sn,

            @Size(max = 32, message = "state must be <= 32 chars")
            String state,

            Double temperature,

            @Min(value = 0, message = "batteryPct must be >= 0")
            @Max(value = 100, message = "batteryPct must be <= 100")
            Integer batteryPct,

            Integer droneSysid) {
    }

    /** 创建机巢定时任务。cron 语法校验在控制器（需返回 400 而非 404）。 */
    public record CreateSchedule(
            @NotBlank(message = "name is required")
            @Size(max = 128, message = "name must be <= 128 chars")
            String name,

            @NotBlank(message = "cron is required")
            @Size(max = 128, message = "cron must be <= 128 chars")
            String cron,

            @Size(max = 64, message = "templateId must be <= 64 chars")
            String templateId,

            @Size(max = 64, message = "inspectionTemplateId must be <= 64 chars")
            String inspectionTemplateId,

            Object waypoints,

            Boolean enabled) {
    }

    /** 启停机巢定时任务（enabled 缺省视为 true，与旧行为一致）。 */
    public record SetScheduleEnabled(Boolean enabled) {
    }
}
