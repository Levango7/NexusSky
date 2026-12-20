package io.aerofleet.cloud.license;

/**
 * License 写请求 DTO。
 *
 * <p>激活此前收裸 {@code Map<String,String>}。缺参数的既有语义是
 * {@code 200 + success=false + 明确缺失项}（而非 400），因此这里不加
 * Bean Validation 必填注解，缺参判断仍由控制器保留。
 */
public final class LicenseRequests {

    private LicenseRequests() {
    }

    /** 激活 License。 */
    public record Activate(String activationCode, String tenantId, String machineId) {
    }
}
