package io.aerofleet.cloud.autodispatch;

/**
 * 语音对讲写请求 DTO。
 *
 * <p>广播喊话此前收裸 {@code Map<String,Object>}：text 取任意类型转字符串、
 * volume 手写解析。改 DTO 后类型由 Jackson 绑定；文本合法性仍由
 * {@link VoiceIntercomService#broadcast} 校验并返回业务结果。
 */
public final class VoiceIntercomRequests {

    private VoiceIntercomRequests() {
    }

    /** 广播喊话：text 为播报文本；volume 缺省 0（由服务端解释默认音量）。 */
    public record Broadcast(String text, Integer volume) {
    }
}
