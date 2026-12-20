package io.aerofleet.cloud.security;

import io.aerofleet.cloud.audit.AuditInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 安全拦截器注册配置。
 * <p>
 * 注册 {@link RoleInterceptor}（RBAC 角色校验）、{@link AuditInterceptor}（操作审计日志）和
 * {@link SysidVisibilityInterceptor}（路径带 {@code {sysid}} 的端点的租户可见性守卫），
 * 拦截 {@code /api/**} 路径。
 * <p>
 * 两个拦截器内部均通过配置开关控制是否生效：
 * <ul>
 *   <li>RoleInterceptor — {@code aerofleet.security.rbac-enabled}（默认 false）</li>
 *   <li>AuditInterceptor — {@code aerofleet.audit.enabled}（默认 true），仅记录不阻断</li>
 * </ul>
 * 可见性守卫没有开关：它与 {@code DeviceRegistry.get()} 的可见性过滤同口径、同生共死，
 * 可配置的「租户能否碰别租户的设备」不是一个应该存在的选项。
 * <p>
 * dev-mode=true 时 RBAC 自动跳过，审计日志仍记录（不破坏现有功能）。
 */
@Configuration
public class SecurityInterceptorConfig implements WebMvcConfigurer {

    private final RoleInterceptor roleInterceptor;
    private final AuditInterceptor auditInterceptor;
    private final SysidVisibilityInterceptor sysidVisibilityInterceptor;

    public SecurityInterceptorConfig(RoleInterceptor roleInterceptor,
                                     AuditInterceptor auditInterceptor,
                                     SysidVisibilityInterceptor sysidVisibilityInterceptor) {
        this.roleInterceptor = roleInterceptor;
        this.auditInterceptor = auditInterceptor;
        this.sysidVisibilityInterceptor = sysidVisibilityInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 审计拦截器优先执行（先记录再校验），仅记录不阻断
        registry.addInterceptor(auditInterceptor)
                .addPathPatterns("/api/**");
        // RBAC 角色拦截器
        registry.addInterceptor(roleInterceptor)
                .addPathPatterns("/api/**");
        // 租户可见性守卫排在角色之后：先答「你能不能调这个端点」（403），再答「这台设备是不是你的」（404）
        registry.addInterceptor(sysidVisibilityInterceptor)
                .addPathPatterns("/api/**");
    }
}