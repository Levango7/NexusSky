package io.aerofleet.cloud.security;

import io.aerofleet.cloud.config.MavlinkSigningConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;

import java.io.InputStream;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * **部署级**回归：prod profile 缺必需变量时，后端**确实起不来**。
 *
 * <h2>为什么是"部署级"而不是单元级</h2>
 *
 * <p>本类不是把几个常量喂给 bean，而是：
 * <ol>
 *   <li>加载**真实的生产配置文件** {@code application-prod.properties}（classpath 上的那一份，
 *       与 `deploy/k8s/secret.yaml` / helm values 注入的是同一批键）；</li>
 *   <li>让 Spring 按生产口径解析其中的 {@code ${ENV}} 占位符——**变量缺失就解析不出来**，
 *       这正是生产上"没注入 ⇒ 起不来"的机制；</li>
 *   <li>用**真实的 bean**（{@link JwtTokenProvider} / {@link MavlinkSigningConfiguration} /
 *       {@link DeploymentSecretsGuard}）装配上下文，断言它真的失败。</li>
 * </ol>
 *
 * <h2>被钉住的行为（2026-12-02 起 prod/staging 的新姿态）</h2>
 *
 * <ul>
 *   <li>缺 {@code MAVLINK_SIGNING_SECRET_KEY} ⇒ 启动失败（prod 签名默认开启且口令无缺省）；</li>
 *   <li>缺 {@code AEROFLEET_JWT_PRIVATE_KEY} / {@code AEROFLEET_JWT_PUBLIC_KEY} ⇒ 启动失败
 *       （prod 显式 RS256，且后端在 prod 下不再允许静默降级成 HS256）；</li>
 *   <li>变量**注入了但仍是占位串** ⇒ 被 {@link DeploymentSecretsGuard} 拦下并点名属性
 *       （公开字面量上岗 = 可伪造 token / 可自造签名帧）；</li>
 *   <li><b>正向对照</b>：变量齐全 ⇒ 上下文<b>能起来</b>——否则上面几条失败可能与本测试
 *       无关的原因（缺别的变量、配置写错）有关，断言就不成立。</li>
 * </ul>
 *
 * <p>为什么不用真 PG：prod profile 的数据源缺省是 PostgreSQL，而 H2 会绕开 PG 方言验证
 * （仓库既有立场见 {@code scripts/ci-integration-test.sh} 的说明）。本测试只关心
 * "凭据缺失 ⇒ 起不来"这条**与数据库无关**的通路，因此用最小上下文隔离掉数据源。
 * 整应用 + 真 PG 的 prod profile 通路由 CI 的 integration 腿（Pass C）覆盖。
 */
@DisplayName("部署级：prod profile 缺必需变量 ⇒ 启动失败")
class ProdProfileRequiredSecretsTest {

    /**
     * prod profile 里全部"无默认值"的变量——缺任何一个都会让生产起不来。
     * （清单由 {@code application-prod.properties} 里 {@code ${ENV}} 形式的占位符枚举而来，
     * 少一个就意味着本测试的"正向对照"会因无关原因失败。）
     */
    private static final List<String> REQUIRED_ENV_VARS = List.of(
            "AEROFLEET_ENCRYPTION_KEY",
            "AEROFLEET_JWT_PRIVATE_KEY",
            "AEROFLEET_JWT_PUBLIC_KEY",
            "AEROFLEET_JWT_SECRET",
            "AEROFLEET_USERS",
            "MAVLINK_SIGNING_SECRET_KEY",
            "SPRING_DATASOURCE_PASSWORD");

    private static final String JWT_SECRET = "prod-profile-test-jwt-secret-0123456789ab";
    private static final String ENC_KEY = "prod-profile-test-encryption-key-0123456789";
    private static final String SIGNING_KEY = "prod-profile-test-signing-key-0123456789";

    private String privatePem;
    private String publicPem;

    @BeforeEach
    void makeKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        privatePem = pem("PRIVATE KEY", ((RSAPrivateKey) kp.getPrivate()).getEncoded());
        publicPem = pem("PUBLIC KEY", ((RSAPublicKey) kp.getPublic()).getEncoded());
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    /**
     * 用**真实的** prod 配置文件 + 真实 bean 跑一个上下文。
     *
     * @param omitEnvVar 要"模拟缺失"的环境变量名（null = 全部给齐）
     * @param overrides  额外的属性覆盖
     */
    private ApplicationContextRunner prodContext(String omitEnvVar, String... overrides) {
        Properties prod = loadProdProperties();
        List<String> props = new ArrayList<>();
        for (String name : prod.stringPropertyNames()) {
            props.add(name + "=" + prod.getProperty(name));
        }
        // 环境变量 → 同名属性（Spring 的 ${AEROFLEET_*} 占位符正是这样从环境里取值）
        for (String env : REQUIRED_ENV_VARS) {
            if (env.equals(omitEnvVar)) {
                continue;                       // 模拟"没注入这个变量"
            }
            props.add(env + "=" + valueFor(env));
        }
        props.addAll(List.of(overrides));

        return new ApplicationContextRunner()
                .withUserConfiguration(JwtTokenProvider.class,
                        DeploymentSecretsGuard.class,
                        MavlinkSigningConfiguration.class,
                        // 关键：补上占位符解析器。
                        // ApplicationContextRunner 默认**不注册**它 ⇒ @Value 拿到的会是
                        // 字面量 "${AEROFLEET_JWT_PRIVATE_KEY}"，缺变量也不报错——
                        // 那与真实启动不符（真实 Spring Boot 启动里 prod 的 ${ENV}
                        // 解析不出来 ⇒ 启动失败，CI 的"裸跑 prod 必崩"就是这条）。
                PropertySourcesPlaceholderConfigurer.class)
                .withPropertyValues(props.toArray(new String[0]));
    }

    private String valueFor(String env) {
        return switch (env) {
            case "AEROFLEET_JWT_SECRET" -> JWT_SECRET;
            case "AEROFLEET_USERS" -> "admin:prod-profile-test-password:ADMIN";
            case "AEROFLEET_ENCRYPTION_KEY" -> ENC_KEY;
            case "AEROFLEET_JWT_PRIVATE_KEY" -> privatePem;
            case "AEROFLEET_JWT_PUBLIC_KEY" -> publicPem;
            case "MAVLINK_SIGNING_SECRET_KEY" -> SIGNING_KEY;
            case "SPRING_DATASOURCE_PASSWORD" -> "prod-profile-test-db-password";
            default -> throw new IllegalArgumentException("unknown env var " + env);
        };
    }

    /** 读 classpath 上的生产配置文件（与 deploy/k8s/secret.yaml 注入的是同一批键）。 */
    private static Properties loadProdProperties() {
        try (InputStream in = ProdProfileRequiredSecretsTest.class.getClassLoader()
                .getResourceAsStream("application-prod.properties")) {
            assertThat(in).as("classpath 上找不到 application-prod.properties——profile 文件被挪走了？").isNotNull();
            Properties props = new Properties();
            props.load(in);
            return props;
        } catch (Exception e) {
            throw new IllegalStateException("读取 application-prod.properties 失败", e);
        }
    }

    /** 拼接异常因果链上的所有消息（Spring 的包装措辞不保证）。 */
    private static String messageChain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c.getMessage() != null) {
                sb.append(c.getMessage()).append(" | ");
            }
        }
        return sb.toString();
    }

    // ==================== 正向对照 ====================

    @Test
    @DisplayName("正向对照：变量齐全 ⇒ prod profile 的真实 bean 能装配起来")
    void allSecretsPresent_contextStarts() {
        prodContext(null).run(ctx -> {
            assertThat(ctx.getStartupFailure())
                    .as("变量齐全时不应启动失败（否则下面几条断言可能与本测试无关）：%s",
                            ctx.getStartupFailure() == null ? "" : messageChain(ctx.getStartupFailure()))
                    .isNull();
            assertThat(ctx).hasSingleBean(JwtTokenProvider.class);
            assertThat(ctx).hasSingleBean(DeploymentSecretsGuard.class);
        });
    }

    // ==================== 缺变量 ⇒ 起不来 ====================

    @Test
    @DisplayName("缺 MAVLINK_SIGNING_SECRET_KEY ⇒ 启动失败且点名它")
    void missingSigningSecret_failsStartupNamingIt() {
        prodContext("MAVLINK_SIGNING_SECRET_KEY").run(ctx -> {
            assertThat(ctx.getStartupFailure()).as("prod 签名默认开启且口令无缺省，缺失必须起不来").isNotNull();
            assertThat(messageChain(ctx.getStartupFailure()))
                    .as("失败信息必须点名缺失的变量，否则运维无从定位")
                    .contains("MAVLINK_SIGNING_SECRET_KEY");
        });
    }

    @Test
    @DisplayName("缺 AEROFLEET_JWT_PRIVATE_KEY ⇒ 启动失败且点名它")
    void missingJwtPrivateKey_failsStartupNamingIt() {
        prodContext("AEROFLEET_JWT_PRIVATE_KEY").run(ctx -> {
            assertThat(ctx.getStartupFailure()).as("prod 显式 RS256 且私钥无缺省，缺失必须起不来").isNotNull();
            assertThat(messageChain(ctx.getStartupFailure()))
                    .contains("AEROFLEET_JWT_PRIVATE_KEY");
        });
    }

    @Test
    @DisplayName("缺 AEROFLEET_JWT_PUBLIC_KEY ⇒ 启动失败且点名它")
    void missingJwtPublicKey_failsStartupNamingIt() {
        prodContext("AEROFLEET_JWT_PUBLIC_KEY").run(ctx -> {
            assertThat(ctx.getStartupFailure()).as("prod 显式 RS256 且公钥无缺省，缺失必须起不来").isNotNull();
            assertThat(messageChain(ctx.getStartupFailure()))
                    .contains("AEROFLEET_JWT_PUBLIC_KEY");
        });
    }

    // ==================== 变量在但仍是占位串 ⇒ 守卫拦下 ====================

    @Test
    @DisplayName("注入的仍是仓库内占位串 ⇒ 守卫拦下并点名属性")
    void placeholderValuesRejectedByGuard() {
        // 只装守卫一个 bean：这样"被拦下"这件事的**原因**就是守卫本身。
        // 若把 JwtTokenProvider 也装上，占位串会先被它的 PEM 解析拒掉（"无法解析 RSA 私钥"），
        // 报错指向别处，断言就测不到"守卫点名了哪个属性"这件事。
        guardOnlyContext(
                        "AEROFLEET_JWT_PRIVATE_KEY=REPLACE_WITH_AEROFLEET_JWT_PRIVATE_KEY",
                        "AEROFLEET_JWT_PUBLIC_KEY=REPLACE_WITH_AEROFLEET_JWT_PUBLIC_KEY",
                        "MAVLINK_SIGNING_SECRET_KEY=REPLACE_WITH_MAVLINK_SIGNING_SECRET_KEY")
                .run(ctx -> {
                    assertThat(ctx.getStartupFailure())
                            .as("公开字面量上岗必须让启动失败（能伪造 token / 自造签名帧）")
                            .isNotNull();
                    String chain = messageChain(ctx.getStartupFailure());
                    assertThat(chain)
                            .as("失败信息必须点名是哪个属性仍是占位串，实际: %s", chain)
                            .containsAnyOf("jwt.private-key", "jwt.public-key", "mavlink.signing.secret-key");
                });
    }

    /**
     * 只装 {@link DeploymentSecretsGuard} 的上下文（其余属性仍来自真实 prod 配置文件）。
     *
     * <p>用于单独验守卫自己的判定——避免被别的 bean 的失败原因掩盖。
     */
    private ApplicationContextRunner guardOnlyContext(String... overrides) {
        Properties prod = loadProdProperties();
        List<String> props = new ArrayList<>();
        for (String name : prod.stringPropertyNames()) {
            props.add(name + "=" + prod.getProperty(name));
        }
        for (String env : REQUIRED_ENV_VARS) {
            props.add(env + "=" + valueFor(env));
        }
        props.addAll(List.of(overrides));

        return new ApplicationContextRunner()
                .withUserConfiguration(DeploymentSecretsGuard.class)
                .withPropertyValues(props.toArray(new String[0]));
    }
}
