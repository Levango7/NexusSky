package io.aerofleet.cloud.security;

/**
 * 更新用户的请求体 DTO（{@code PUT /api/v1/users/{id}} 局部更新）。
 * <p>
 * 为什么不能复用创建用的 {@link UserRequest}：创建要求 username / password / role 必填
 * （{@code @NotBlank}），而更新是局部更新——四个字段全部可选，只改请求体里出现的字段。
 * 复用创建 DTO 会让 {@code @Valid} 在 PUT 上强制要求 username/password/role：
 * 前端 {@code api.updateUser} 实际发送的 {@code {role, enabled, tenantId, password?}}
 * 不带 username，任何更新都被 Bean Validation 直接 400（username is required），
 * 只传 {@code {"enabled": false}} 之类的局部请求同样 400。
 * <p>
 * {@code enabled} 刻意没有默认值：省略时必须保持原值。若像创建 DTO 那样默认 {@code true}，
 * 任意一次更新（例如只改密码或角色）都会把已禁用账号悄悄重新启用。
 * <p>
 * 不允许修改 username，故本 DTO 不含该字段；请求体里多带的 username 由 Jackson 忽略。
 */
public class UserUpdateRequest {

    /** 新密码明文（可选；省略或空白表示不改密码）。 */
    private String password;

    /** 角色（可选：ADMIN/OPERATOR/OBSERVER）。 */
    private String role;

    /** 所属租户 ID（可选；省略保持原值）。 */
    private Integer tenantId;

    /** 是否启用（可选；省略保持原值——不能默认 true）。 */
    private Boolean enabled;

    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }

    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }

    public Integer getTenantId() { return tenantId; }
    public void setTenantId(Integer tenantId) { this.tenantId = tenantId; }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
}
