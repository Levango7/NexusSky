package io.aerofleet.cloud.license;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * License 校验拦截器。
 * <p>
 * 在每个 HTTP 请求到达 Controller 之前校验 License 有效性。
 * <ul>
 *   <li>{@code aerofleet.license.enabled=false}（默认）时跳过校验，不破坏现有测试；</li>
 *   <li>{@code aerofleet.license.enabled=true} 时校验 License，无效则返回 403 + JSON 错误。</li>
 * </ul>
 * <p>
 * 模块校验：请求路径 → 模块的映射与白名单<b>全部</b>收敛在 {@link LicenseModuleMap}
 * （全仓唯一真相源）。本类只负责「解析 → 判定 → 拒绝」的管道，不再内联路径表。
 * <p>
 * <b>fail-closed（2026-10-05 修正）</b>：此前本类内联的映射表只覆盖 5 个路径前缀，
 * 实测只约束 35/343 = 10.2% 的端点，其余 89.8% 只校验有效期而不校验模块授权——
 * 买了基础版的客户可访问全部未付费模块，三档定价技术上不可执行。
 * 现改为：未在 {@link LicenseModuleMap} 登记的路径一律按未授权处理并 403。
 * <p>
 * dev 模式（{@code aerofleet.security.dev-mode=true}）跳过模块校验。
 * <p>
 * 每日 API 配额：License 有效期与模块校验通过后，业务路径按 UTC 自然日计数，
 * 超限返回 429（白名单路径不计数，{@code maxApiCallsPerDay<=0} 无限制）。
 * 计数实现见 {@link LicenseQuota}（进程内、单实例口径）。
 *
 * @author AeroFleet Cloud Team
 */
@Component
public class LicenseInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(LicenseInterceptor.class);

    private final LicenseService licenseService;
    private final LicenseQuota quota;
    private final boolean enabled;
    private final boolean devMode;
    private final ObjectMapper objectMapper;

    public LicenseInterceptor(LicenseService licenseService,
                              LicenseQuota quota,
                              @Value("${aerofleet.license.enabled:false}") boolean enabled,
                              @Value("${aerofleet.security.dev-mode:false}") boolean devMode,
                              ObjectMapper objectMapper) {
        this.licenseService = licenseService;
        this.quota = quota;
        this.enabled = enabled;
        this.devMode = devMode;
        this.objectMapper = objectMapper;
        // 启动守卫（2026-12-23 D1 裁决）：prod + license.enabled=true + 空 license key
        // ⇒ 拒绝启动（fail-fast，与 LicenseService 构造器的 jwt-secret 守卫同口径）。
        // 为什么：未配置 key 时 LicenseService 回落到「全模块、永不过期、设备/调用不限」的
        // 开发版授权——在非 dev 模式下这等于「忘配 license = 免费拿到完整版」，
        // 且没有任何日志或错误提示；与把占位串当真凭据是同一类失效。
        // dev 模式（local/CI）保持宽松：dev-mode=true 或显式 license.enabled=false
        // （例如本地编排/集成测试脚本）不触发本守卫。
        if (enabled && !devMode && licenseService.isUnlicensed()) {
            throw new IllegalStateException(
                    "License 未配置：aerofleet.license.enabled=true 且非 dev 模式（aerofleet.security.dev-mode=false），"
                            + "但 aerofleet.license.key 为空——空 key 会回落到全模块、永不过期的开发版授权"
                            + "（等价于免费完整版），生产环境拒绝以开发版启动。"
                            + "请注入正式 license：环境变量 AEROFLEET_LICENSE_KEY"
                            + "（= aerofleet.license.key）与验签公钥 AEROFLEET_LICENSE_PUBLIC_KEY"
                            + "（= aerofleet.license.public-key，由 LicenseIssuer 签发，见 README「许可与商业授权」）。"
                            + "仅本地/CI 无需授权时请用 dev profile 或显式设置 aerofleet.license.enabled=false。");
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!enabled) {
            return true;
        }

        LicenseInfo info = licenseService.getLicenseInfo();
        if (!licenseService.validateLicense(info)) {
            log.warn("License 校验失败，拒绝请求: {} {}", request.getMethod(), request.getRequestURI());
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=UTF-8");
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", 403);
            error.put("error", "License Invalid");
            error.put("message", "License 已过期或未激活，请联系供应商");
            response.getWriter().write(objectMapper.writeValueAsString(error));
            return false;
        }

        // 模块校验（dev 模式跳过）
        String requiredModule = LicenseModuleMap.resolve(request.getRequestURI());
        if (!devMode) {
            // null = 白名单路径（认证 / License 自管理 / 健康 / OpenAPI），显式放行
            if (requiredModule != null) {
                // 未归类前缀（MODULE_UNCLASSIFIED）不在 ALL_MODULES 中，
                // hasModule 恒 false → 必然 403。这是「新增控制器忘记登记模块」
                // 被暴露而非静默变免费功能的机制。
                if (LicenseModuleMap.MODULE_UNCLASSIFIED.equals(requiredModule)) {
                    log.error("模块映射缺失，按未授权拒绝（fail-closed）: {} {} —— "
                                    + "请将此前缀登记进 LicenseModuleMap.PREFIX_TO_MODULE",
                            request.getMethod(), request.getRequestURI());
                    writeForbidden(response, "Module Not Licensed",
                            "接口未登记模块归属，已按未授权拒绝（请联系供应商）");
                    return false;
                }
                if (!info.hasModule(requiredModule)) {
                    log.warn("模块授权校验失败: 请求路径={}, 需要模块={}, 已授权模块={}, tenant={}",
                            request.getRequestURI(), requiredModule, info.getModules(), info.getTenantId());
                    writeForbidden(response, "Module Not Licensed",
                            "当前 License 未授权模块: " + requiredModule);
                    return false;
                }
            }
        }

        // 每日 API 配额：只对业务路径计数（白名单 null 不计数），<=0 视为无限制。
        // CORS 预检不是业务调用，不消耗配额。
        // 放在模块校验之后：因未授权/未登记模块被拒的请求不消耗客户配额。
        if (requiredModule != null
                && !"OPTIONS".equalsIgnoreCase(request.getMethod())
                && !quota.tryAcquire(info, info.getMaxApiCallsPerDay())) {
            log.warn("License 每日 API 配额用尽: tenant={}, limit={}, path={} {}",
                    info.getTenantId(), info.getMaxApiCallsPerDay(),
                    request.getMethod(), request.getRequestURI());
            response.setStatus(429);
            response.setContentType("application/json;charset=UTF-8");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", 429);
            body.put("error", "License Quota Exceeded");
            body.put("message", "License 每日 API 调用额度已用尽，请明日再试或升级授权");
            response.getWriter().write(objectMapper.writeValueAsString(body));
            return false;
        }

        return true;
    }

    /** 写出 403 + JSON 错误体（有效期失败与模块失败共用，避免两处各写一份格式）。 */
    private void writeForbidden(HttpServletResponse response, String error, String message)
            throws Exception {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 403);
        body.put("error", error);
        body.put("message", message);
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
