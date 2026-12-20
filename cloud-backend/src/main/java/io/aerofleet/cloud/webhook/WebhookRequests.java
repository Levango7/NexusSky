package io.aerofleet.cloud.webhook;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Webhook 写请求 DTO。
 *
 * <p>注册此前收裸 {@code Map<String,Object>}：url/events 手写强转，类型错时
 * 会 ClassCastException。改 DTO 后结构由 Jackson 绑定；URL 合法性与 events
 * 非空仍由控制器保留原有 400 文案与 SSRF 校验链。
 */
public final class WebhookRequests {

    private WebhookRequests() {
    }

    /** 注册 webhook：url 必填且必须 http(s)；secret 可选；events 必填非空（控制器校验）。 */
    public record Register(
            @NotBlank(message = "url is required")
            @Size(max = 2048, message = "url must be <= 2048 chars")
            String url,

            @Size(max = 256, message = "secret must be <= 256 chars")
            String secret,

            List<String> events) {
    }
}
