package io.aerofleet.cloud.voicecmd;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 语音指挥写请求 DTO。
 *
 * <p>此前 {@code /parse} 与 {@code /broadcast/{sysid}} 收 {@code Map<String,String>}，
 * 空文本靠控制器手写判断。改 DTO 后 {@code text} 缺失/空白统一走 400 信封；
 * parse 的 500 字符上限沿用 {@link VoiceCommandController#MAX_TEXT_CHARS}。
 */
public final class VoiceCommandRequests {

    private VoiceCommandRequests() {
    }

    /** 语音解析请求：text 必填且不超过 500 字符。 */
    public record ParseRequest(
            @NotBlank(message = "body must contain a non-empty 'text' field")
            @Size(max = VoiceCommandController.MAX_TEXT_CHARS,
                    message = "'text' must not exceed 500 characters")
            String text) {
    }

    /** 语音播报请求：text 必填（无长度上限，沿用旧行为）。 */
    public record BroadcastRequest(
            @NotBlank(message = "body must contain a non-empty 'text' field")
            String text) {
    }
}
