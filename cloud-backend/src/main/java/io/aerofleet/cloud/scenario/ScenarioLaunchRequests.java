package io.aerofleet.cloud.scenario;

import java.util.Map;

/**
 * 场景启动写请求 DTO。
 *
 * <p>一键启动此前收裸 {@code Map<String,Object>}：lat/lon 手写解析、overrides
 * 强转。改 DTO 后 lat/lon 可空（缺省 0），overrides 保持原样透传给
 * {@code applyOverrides}（模板覆盖是开放键值集合，不强行收窄）。
 */
public final class ScenarioLaunchRequests {

    private ScenarioLaunchRequests() {
    }

    /** 一键启动场景。 */
    public record Launch(Double lat, Double lon, Map<String, Object> overrides) {
    }
}
