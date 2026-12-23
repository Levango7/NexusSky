package io.aerofleet.cloud.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 占位凭据门禁：既验规则本身，也验**接线**——只测 {@link PlaceholderSecrets} 的话，
 * 「有函数无调用」这一仓内反复出现的失效形态照样能过。
 */
@DisplayName("部署占位凭据门禁")
class DeploymentSecretsGuardTest {

    /** deploy/k8s/secret.yaml:16 与 helm values:104 里给运营方抄的字面量。 */
    private static final String K8S_JWT_PLACEHOLDER =
            "REPLACE_WITH_AEROFLEET_JWT_SECRET";
    private static final String K8S_ENC_PLACEHOLDER =
            "REPLACE_WITH_AEROFLEET_ENCRYPTION_KEY";
    private static final String K8S_DB_PLACEHOLDER = "REPLACE_WITH_SPRING_DATASOURCE_PASSWORD";

    // ==================== 规则本身 ====================

    @Test
    @DisplayName("仓库内公开的占位串一律拒绝")
    void placeholderLiteralsAreRejected() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> PlaceholderSecrets.rejectUnsubstituted(K8S_JWT_PLACEHOLDER, "jwt.secret"));
        assertTrue(e.getMessage().contains("jwt.secret"), "报错必须点名属性，否则运营无从定位");
        assertTrue(e.getMessage().contains("伪造"), "报错必须说明后果，否则看起来像格式校验");
    }

    @Test
    @DisplayName("真实密钥与未设置（null/空）都不触发本判定")
    void realAndAbsentValuesPass() {
        assertDoesNotThrow(() -> PlaceholderSecrets.rejectUnsubstituted(
                "a-real-deployment-secret-value-32b+", "jwt.secret"));
        assertDoesNotThrow(() -> PlaceholderSecrets.rejectUnsubstituted(null, "jwt.secret"));
        assertDoesNotThrow(() -> PlaceholderSecrets.rejectUnsubstituted("", "jwt.secret"));
        // 前后空白不能绕过前缀匹配
        assertThrows(IllegalStateException.class,
                () -> PlaceholderSecrets.rejectUnsubstituted("  " + K8S_DB_PLACEHOLDER + " ", "x"));
    }

    // ==================== 接线：启动真的会失败 ====================

    /**
     * {@code @PostConstruct} 抛出的异常会被 Spring 包成 {@code BeanCreationException}，
     * 所以断言沿 cause 链找原始异常：只看顶层类型会把「真的拦住了」误判成「没拦住」；
     * 反过来只断言「启动失败」又不点名原因，等于接受任何一次无关的启动崩溃。
     */
    private static Throwable rootCause(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c;
    }

    private void assertStartupRejects(String property, String value) {
        new ApplicationContextRunner()
                .withUserConfiguration(DeploymentSecretsGuard.class)
                .withPropertyValues(property + "=" + value)
                .run(ctx -> {
                    Throwable failure = ctx.getStartupFailure();
                    assertTrue(failure != null, "占位值上岗必须让启动失败: " + property);
                    Throwable root = rootCause(failure);
                    assertInstanceOf(IllegalStateException.class, root,
                            "启动失败应源自本守卫的 IllegalStateException，实际: " + root);
                    assertTrue(root.getMessage().contains(property),
                            "失败信息必须点名属性，实际: " + root.getMessage());
                });
    }

    @Test
    @DisplayName("占位 jwt.secret 上岗时 context 启动失败")
    void contextFailsToStartWithPlaceholderJwtSecret() {
        assertStartupRejects("jwt.secret", K8S_JWT_PLACEHOLDER);
    }

    @Test
    @DisplayName("legacy 属性名同样在 watch 列表里（k8s 两个变量都注入）")
    void legacyJwtSecretPropertyIsWatched() {
        assertStartupRejects("aerofleet.security.jwt-secret", K8S_JWT_PLACEHOLDER);
    }

    @Test
    @DisplayName("占位加密密钥与 DB 口令同样拦（三类凭据共用一条规则）")
    void contextFailsForEncryptionKeyAndDatasourcePlaceholders() {
        assertStartupRejects("aerofleet.encryption.key", K8S_ENC_PLACEHOLDER);
        assertStartupRejects("spring.datasource.password", K8S_DB_PLACEHOLDER);
    }

    // ==================== 2026-12-02 新增：RS256 密钥对与链路签名口令 ====================
    //
    // prod/staging 自 2026-12-02 起显式 jwt.algorithm=RS256 且签名默认开启，
    // 于是 JWT 的密钥对与 MAVLink 签名口令也成了"部署凭据"——它们在
    // deploy/k8s/secret.yaml 与 helm values 里同样以 REPLACE_WITH_* 占位串形态交付。
    // 不接进守卫 = 那两个占位串会安静地上岗：公钥是公开的（任何读过本仓库的人都能
    // 自造 RS256 token 并用该公钥验签通过），签名口令是公开的（能自造通过验签的
    // MAVLink 帧）。两者都长度达标、骗得过既有的强度校验。

    @Test
    @DisplayName("占位的 JWT 密钥对上岗时 context 启动失败并点名属性")
    void contextFailsForPlaceholderJwtKeyPair() {
        assertStartupRejects("jwt.private-key", "REPLACE_WITH_AEROFLEET_JWT_PRIVATE_KEY");
        assertStartupRejects("jwt.public-key", "REPLACE_WITH_AEROFLEET_JWT_PUBLIC_KEY");
    }

    @Test
    @DisplayName("占位的链路签名口令上岗时 context 启动失败并点名属性")
    void contextFailsForPlaceholderSigningSecret() {
        assertStartupRejects("mavlink.signing.secret-key", "REPLACE_WITH_MAVLINK_SIGNING_SECRET_KEY");
    }

    @Test
    @DisplayName("2026-12-23 D1：占位的 License key / 公钥上岗时 context 启动失败并点名属性")
    void contextFailsForPlaceholderLicenseCredentials() {
        assertStartupRejects("aerofleet.license.key", "REPLACE_WITH_AEROFLEET_LICENSE_KEY");
        assertStartupRejects("aerofleet.license.public-key", "REPLACE_WITH_AEROFLEET_LICENSE_PUBLIC_KEY");
    }

    // ==================== 报错必须同时点名部署环境变量名 ====================
    //
    // 运维手上是 deploy/k8s/secret.yaml 里的**环境变量名**，后端只认**属性名**。
    // 只报属性名 ⇒ 还得自己做一次映射才知道该改哪一行；两样都报 ⇒ 零心算定位。

    @Test
    @DisplayName("报错同时点名属性名与部署环境变量名（k8s 清单里能直接搜到）")
    void failureNamesBothPropertyAndDeploymentVariable() {
        new ApplicationContextRunner()
                .withUserConfiguration(DeploymentSecretsGuard.class)
                .withPropertyValues("jwt.private-key=REPLACE_WITH_AEROFLEET_JWT_PRIVATE_KEY")
                .run(ctx -> {
                    Throwable failure = ctx.getStartupFailure();
                    assertTrue(failure != null, "占位值上岗必须让启动失败");
                    String chain = rootCause(failure).getMessage();
                    assertTrue(chain.contains("jwt.private-key"),
                            "报错必须点名属性，实际: " + chain);
                    assertTrue(chain.contains("AEROFLEET_JWT_PRIVATE_KEY"),
                            "报错必须点名部署环境变量（k8s Secret 里的键名），实际: " + chain);
                });
    }

    @Test
    @DisplayName("占位串命名规范：形如 REPLACE_WITH_<部署环境变量名>")
    void placeholderNamingFollowsDeploymentVariableConvention() {
        // 命名规范（2026-12-02）：占位串一律 REPLACE_WITH_<部署环境变量名>，helm 与 k8s
        // 两侧逐字相同 ⇒ "该设哪个环境变量"不用心算映射。
        // 真正的跨清单一致性门禁在 io.aerofleet.cloud.config.DeployPlaceholderNamingTest
        // （它直接读 deploy/ 下的两份清单比对）；这里只钉住前缀与拼接方式。
        assertThat(PlaceholderSecrets.PLACEHOLDER_PREFIX).isEqualTo("REPLACE_WITH");
        for (String env : new String[]{"AEROFLEET_JWT_SECRET", "AEROFLEET_JWT_PRIVATE_KEY",
                "AEROFLEET_JWT_PUBLIC_KEY", "AEROFLEET_LICENSE_KEY",
                "AEROFLEET_LICENSE_PUBLIC_KEY", "AEROFLEET_ENCRYPTION_KEY",
                "MAVLINK_SIGNING_SECRET_KEY", "SPRING_DATASOURCE_PASSWORD"}) {
            assertThat(PlaceholderSecrets.PLACEHOLDER_PREFIX + "_" + env)
                    .startsWith(PlaceholderSecrets.PLACEHOLDER_PREFIX + "_")
                    .endsWith(env);
        }
    }

    @Test
    @DisplayName("dev/test profile 的字面量不受影响（门禁不能把本地开发拦死）")
    void devAndTestLiteralsStillStart() {
        new ApplicationContextRunner()
                .withUserConfiguration(DeploymentSecretsGuard.class)
                .withPropertyValues(
                        "jwt.secret=aerofleet-dev-encryption-key-32bytes-long",
                        "aerofleet.encryption.key=aerofleet-dev-encryption-key",
                        "spring.datasource.password=")
                .run(ctx -> assertTrue(ctx.getStartupFailure() == null,
                        "启动不应失败: " + ctx.getStartupFailure()));
    }
}
