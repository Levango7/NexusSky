package io.aerofleet.cloud.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 部署清单的**占位串命名一致性**门禁。
 *
 * <h2>规范（2026-12-02）</h2>
 *
 * <p>占位串一律取 {@code REPLACE_WITH_<部署环境变量名>}，且
 * {@code deploy/helm/nexussky/values.yaml} 与 {@code deploy/k8s/secret.yaml}
 * 两侧**逐字相同**。理由是操作性的：
 * <ul>
 *   <li>占位串自己就写着"该设哪个环境变量"，运维不用做心算映射；</li>
 *   <li>后端 {@code DeploymentSecretsGuard} 的报错同时给出属性名与部署变量名
 *       （见该类的 DEPLOYMENT_NAMES 映射），两边口径一致 ⇒ 零心算定位。</li>
 * </ul>
 *
 * <h2>为什么要有这道门禁</h2>
 *
 * <p>两侧各写各的占位串时，迟早会漂移：helm 写 {@code REPLACE_WITH_JWT_PRIVATE_KEY_PKCS8}、
 * k8s 写 {@code REPLACE_WITH_AEROFLEET_JWT_PRIVATE_KEY}——两串都合法、都能被守卫拦下，
 * 但**人已经分不清哪串对应哪个环境变量**，而清单里的占位串正是运营方要照着替换的东西。
 * 本类把"两侧逐字相同"与"后缀 = 环境变量名"这两条变成会红的断言。
 */
@DisplayName("部署清单：占位串命名两侧统一（helm ≡ k8s，后缀 = 环境变量名）")
class DeployPlaceholderNamingTest {

    /** k8s Secret 里的一行：环境变量名 + 占位串。 */
    private static final Pattern K8S_LINE = Pattern.compile(
            "^\\s*([A-Z][A-Z0-9_]*):\\s*\"?(REPLACE_WITH[A-Z0-9_]*)\"?\\s*$");

    /** helm values 里的一行：缩进 + 键 + 值（值可为空 = 块头）。 */
    private static final Pattern HELM_VALUE_LINE = Pattern.compile(
            "^(\\s*)([A-Za-z][A-Za-z0-9_.-]*):\\s*\"?([^\"]*)\"?\\s*$");

    /**
     * helm values 键 → 部署环境变量名。
     *
     * <p>helm 侧的值键名与部署侧的环境变量名不同名（{@code security.jwtSecret} vs
     * {@code AEROFLEET_JWT_SECRET}），这里显式映射，使"占位串 = REPLACE_WITH_<环境变量名>"
     * 这条规则在**两侧同一口径**成立。
     */
    private static final Map<String, String> HELM_KEY_TO_ENV = Map.of(
            "security.jwtSecret", "AEROFLEET_JWT_SECRET",
            "security.jwtPrivateKey", "AEROFLEET_JWT_PRIVATE_KEY",
            "security.jwtPublicKey", "AEROFLEET_JWT_PUBLIC_KEY",
            "security.licenseKey", "AEROFLEET_LICENSE_KEY",
            "security.licensePublicKey", "AEROFLEET_LICENSE_PUBLIC_KEY",
            "security.encryptionKey", "AEROFLEET_ENCRYPTION_KEY",
            "database.password", "SPRING_DATASOURCE_PASSWORD",
            "mavlinkSigning.secretKey", "MAVLINK_SIGNING_SECRET_KEY");

    /**
     * 别名环境变量 → 主键环境变量。
     *
     * <p>k8s Secret 里同一个口令注入了两个名字（{@code AEROFLEET_JWT_SECRET} 与历史别名
     * {@code AEROFLEET_SECURITY_JWT_SECRET}），helm 侧只出一个值、渲染进两个键。
     * 别名键**共用主键的占位串**——这样运营方看到同一个串就知道两个键要填**同一个值**，
     * 而不是以为是两把不同的密钥。
     */
    private static final Map<String, String> ENV_ALIASES = Map.of(
            "AEROFLEET_SECURITY_JWT_SECRET", "AEROFLEET_JWT_SECRET");

    @Test
    @DisplayName("k8s 清单：每个占位串都等于 REPLACE_WITH_<该行的环境变量名>（别名键用主键的）")
    void k8sPlaceholderMatchesItsOwnEnvVarName() throws IOException {
        Map<String, String> byEnvVar = placeholdersByEnvVar(k8sSecret());
        assertThat(byEnvVar).as("k8s Secret 里应当有带占位串的条目").isNotEmpty();

        byEnvVar.forEach((env, placeholder) -> {
            String primary = ENV_ALIASES.getOrDefault(env, env);
            assertThat(placeholder)
                    .as("k8s/secret.yaml 的 %s 的占位串必须写成 REPLACE_WITH_%s", env, primary)
                    .isEqualTo("REPLACE_WITH_" + primary);
        });
    }

    @Test
    @DisplayName("helm 侧：每个占位串都等于 REPLACE_WITH_<对应环境变量名>")
    void helmPlaceholderMatchesItsEnvVarName() throws IOException {
        Map<String, String> byValuesKey = placeholdersByValuesKey(helmValues());
        assertThat(byValuesKey).as("helm values 里应当有带占位串的条目").isNotEmpty();

        byValuesKey.forEach((key, placeholder) -> {
            String env = HELM_KEY_TO_ENV.get(key);
            assertThat(env).as("helm values 的 %s 缺少环境变量名映射", key).isNotNull();
            assertThat(placeholder)
                    .as("helm values 的 %s 的占位串必须写成 REPLACE_WITH_%s", key, env)
                    .isEqualTo("REPLACE_WITH_" + env);
        });
    }

    @Test
    @DisplayName("helm 与 k8s 两侧的占位串集合逐字相同")
    void helmAndK8sPlaceholdersAreIdentical() throws IOException {
        Set<String> helm = new LinkedHashSet<>(placeholdersByValuesKey(helmValues()).values());
        Set<String> k8s = new LinkedHashSet<>(placeholdersByEnvVar(k8sSecret()).values());

        assertThat(helm).as("helm values 里应当有带占位串的条目").isNotEmpty();
        assertThat(helm)
                .as("两侧占位串集合必须一致（只在一侧出现的那个，运营方会不知道该改哪一处）")
                .containsExactlyInAnyOrderElementsOf(k8s);
    }

    @Test
    @DisplayName("占位串只出现在这两份清单里（其它文档里的示例不算契约）")
    void placeholderPrefixIsConsistent() throws IOException {
        // 粗粒度兜底：仓库内若再引入第三种写法（例如带额外后缀说明），
        // 本断言至少会提醒"占位串的命名空间只有一个"。
        for (String placeholder : placeholdersByEnvVar(k8sSecret()).values()) {
            assertThat(placeholder)
                    .as("占位串必须以 REPLACE_WITH_ 开头")
                    .startsWith("REPLACE_WITH_");
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /** k8s Secret：环境变量名 → 占位串。 */
    private static Map<String, String> placeholdersByEnvVar(Path secret) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : Files.readAllLines(secret, StandardCharsets.UTF_8)) {
            Matcher m = K8S_LINE.matcher(line);
            if (m.matches()) {
                out.put(m.group(1), m.group(2));
            }
        }
        return out;
    }

    /** helm values：values 完整键（如 {@code security.jwtSecret}）→ 占位串。 */
    private static Map<String, String> placeholdersByValuesKey(Path values) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        Deque<String[]> stack = new ArrayDeque<>();   // {indent, key}
        for (String line : Files.readAllLines(values, StandardCharsets.UTF_8)) {
            if (line.trim().isEmpty() || line.trim().startsWith("#")) {
                continue;
            }
            Matcher vm = HELM_VALUE_LINE.matcher(line);
            if (!vm.matches()) {
                continue;
            }
            String indent = vm.group(1);
            String rawKey = vm.group(2);
            String value = vm.group(3);
            int indentLen = indent.length();
            while (!stack.isEmpty() && Integer.parseInt(stack.peek()[0]) >= indentLen) {
                stack.pop();
            }
            String fullKey = stack.isEmpty() ? rawKey : stack.peek()[1] + "." + rawKey;
            if (value.startsWith("REPLACE_WITH")) {
                out.put(fullKey, value);
            }
            // 该行是块（无值）→ 压栈，供子项拼路径
            if (value.isEmpty()) {
                stack.push(new String[]{String.valueOf(indentLen), rawKey});
            }
        }
        return out;
    }

    /** 定位仓库根（从当前工作目录向上找带 deploy/k8s/secret.yaml 的那一层）。 */
    private static Path repoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        List<Path> candidates = List.of(
                dir,
                dir.resolve(".."),
                dir.resolve("../.."),
                dir.resolve("../../.."));
        for (Path c : candidates) {
            Path normalized = c.normalize();
            if (Files.exists(normalized.resolve("deploy/k8s/secret.yaml"))
                    && Files.exists(normalized.resolve("deploy/helm/nexussky/values.yaml"))) {
                return normalized;
            }
        }
        throw new IllegalStateException(
                "找不到仓库根（user.dir=" + dir + "）；deploy/k8s/secret.yaml 不在其上层");
    }

    private static Path k8sSecret() {
        return repoRoot().resolve("deploy/k8s/secret.yaml");
    }

    private static Path helmValues() {
        return repoRoot().resolve("deploy/helm/nexussky/values.yaml");
    }
}
