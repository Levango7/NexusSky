package io.aerofleet.cloud.commadapt;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 多模态通信自适应写请求 DTO。
 *
 * <p>手动切换与配置更新此前收裸 {@code Map<String,Object>}：缺 targetLink 靠
 * 手写判断，配置更新用 {@code containsKey} 做字段级合并。改 DTO 后 switch 的
 * 缺字段统一走 400 信封；UpdateConfig 全字段可空，null 即「未提供、保留原值」。
 */
public final class CommSituationRequests {

    private CommSituationRequests() {
    }

    /** 手动切换链路：targetLink = MESH|SATELLITE|CELLULAR（枚举合法性由控制器校验）。 */
    public record SwitchLink(
            @NotBlank(message = "targetLink is required")
            @Size(max = 32, message = "targetLink must be <= 32 chars")
            String targetLink) {
    }

    /** 自适应配置字段级合并（未提供/为 null 的字段保留原值）。 */
    public record UpdateConfig(
            Integer switchThreshold,
            Integer failoverThreshold,
            Long detectionIntervalMs,
            Boolean autoSwitchEnabled,
            Long minStableTimeMs) {
    }
}
