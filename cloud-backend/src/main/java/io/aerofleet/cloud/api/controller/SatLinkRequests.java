package io.aerofleet.cloud.api.controller;

import jakarta.validation.constraints.Size;

/**
 * 卫星链路写请求 DTO。
 *
 * <p>策略切换此前收裸 {@code Map<String,String>}；改 DTO 后结构明确，
 * 空白 strategy 仍由控制器保留原 400 文案（含 validStrategies）。
 */
public final class SatLinkRequests {

    private SatLinkRequests() {
    }

    /** 设置切换策略：NEAR_FIRST|DELAY_OPTIMAL|BANDWIDTH_OPTIMAL|RELIABILITY_OPTIMAL。 */
    public record Strategy(
            @Size(max = 64, message = "strategy must be <= 64 chars")
            String strategy) {
    }
}
