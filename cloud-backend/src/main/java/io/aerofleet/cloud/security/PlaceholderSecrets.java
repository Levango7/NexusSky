package io.aerofleet.cloud.security;

/**
 * 未替换的部署占位凭据在启动时即拒绝。
 *
 * <p>{@code deploy/k8s/secret.yaml} 与 {@code deploy/helm/.../values.yaml} 里给运营方抄的
 * 占位串（{@code REPLACE_WITH_AEROFLEET_JWT_SECRET} 等）本身长度达标、
 * 能通过既有的「≥32 字节」强度校验，于是一次忘替换的部署会**安静地**把仓库里公开的
 * 字符串当 HMAC-SHA256 密钥上岗：任何读过本仓库的人都能自造任意租户/任意角色（含 ADMIN）
 * 的 JWT，凭据加密（{@code aerofleet.encryption.key}）同理变成可解的密文。
 *
 * <p>刻意不挂在 {@code dev-mode} 开关下：dev/test profile 用的是自己的字面量
 * （{@code aerofleet-dev-encryption-key}、{@code test-encryption-key-for-integration-tests}），
 * 不含本前缀，因此这道判定对本地与 CI 零影响；而「prod 才检查」等于把判定挂在
 * 一个可能被忘设的 profile 上——正是这次要修的失效类型。
 *
 * <h2>占位串命名规范（2026-12-02）</h2>
 *
 * <p>占位串一律取 {@code REPLACE_WITH_<部署环境变量名>}，helm 与 k8s 两侧**逐字相同**：
 * <pre>
 *   REPLACE_WITH_AEROFLEET_JWT_SECRET
 *   REPLACE_WITH_AEROFLEET_JWT_PRIVATE_KEY
 *   REPLACE_WITH_AEROFLEET_JWT_PUBLIC_KEY
 *   REPLACE_WITH_AEROFLEET_ENCRYPTION_KEY
 *   REPLACE_WITH_MAVLINK_SIGNING_SECRET_KEY
 *   REPLACE_WITH_SPRING_DATASOURCE_PASSWORD
 * </pre>
 * 这样"该设哪个环境变量"不用再心算映射——占位串自己就写着；而守卫的报错同时给出
 * **属性名**与**部署变量名**，两边都能零心算定位到该改的那一行。
 */
public final class PlaceholderSecrets {

    /** 仓库内所有占位凭据的共同前缀（k8s Secret 与 helm values 两侧一致）。 */
    public static final String PLACEHOLDER_PREFIX = "REPLACE_WITH";

    private PlaceholderSecrets() {
    }

    /**
     * 校验取到的配置值不是未替换的占位串。
     *
     * @param value    实际取到的密钥值；null / 空由调用方既有的必填校验处理
     * @param property 属性名（如 {@code jwt.secret}），用于报错可定位
     * @throws IllegalStateException 值以 {@link #PLACEHOLDER_PREFIX} 开头
     */
    public static void rejectUnsubstituted(String value, String property) {
        rejectUnsubstituted(value, property, null);
    }

    /**
     * 同上，但额外点名**部署环境变量名**。
     *
     * <p>为什么需要：运维手上有的是 {@code deploy/k8s/secret.yaml} 里的环境变量名
     * （{@code AEROFLEET_JWT_PRIVATE_KEY}），而后端只认属性名（{@code jwt.private-key}）。
     * 只报属性名 ⇒ 运维得自己做一次映射才能找到该改哪一行；两样都报 ⇒ 零心算定位。
     *
     * @param value          实际取到的密钥值
     * @param property       属性名
     * @param deploymentName 对应的部署环境变量名；null/unknown 时只报属性名
     * @throws IllegalStateException 值以 {@link #PLACEHOLDER_PREFIX} 开头
     */
    public static void rejectUnsubstituted(String value, String property, String deploymentName) {
        if (value == null) {
            return;
        }
        if (value.trim().startsWith(PLACEHOLDER_PREFIX)) {
            String where = (deploymentName == null || deploymentName.isBlank())
                    ? "属性 '" + property + "'"
                    : "属性 '" + property + "'（部署变量 " + deploymentName + "）";
            throw new IllegalStateException("部署凭据未替换：" + where
                    + " 仍是仓库内公开的占位串（前缀 " + PLACEHOLDER_PREFIX + "）。"
                    + "该值长度达标，会骗过既有的 ≥32 字节强度校验，但它写在 "
                    + "deploy/k8s/secret.yaml 与 deploy/helm/nexussky/values.yaml 里，"
                    + "任何人据此可伪造任意租户/ADMIN 的 JWT、解密已存凭据或自造通过验签的 MAVLink 帧。"
                    + "请用部署侧的密钥管理生成真实值后重启"
                    + "（helm 侧：--set security.jwtSecret=…；k8s 侧：改 Secret 里对应的环境变量）。");
        }
    }
}
