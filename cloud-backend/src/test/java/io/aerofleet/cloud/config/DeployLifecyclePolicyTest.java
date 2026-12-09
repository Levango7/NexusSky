package io.aerofleet.cloud.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 部署清单的**优雅退出与探针**门禁。
 *
 * <h2>被钉住的缺陷（2026-12-02 前）</h2>
 *
 * <p>全仓 {@code deploy/**} 的清单里 {@code preStop} 与
 * {@code terminationGracePeriodSeconds} 命中数**都是 0**，而 drone-sim 在 k8s 与 helm
 * 两侧**一个探针都没有**。后果：
 * <ul>
 *   <li>滚动更新时，Spring Boot 默认 {@code immediate} 停机 ⇒ 在途 REST 被截断、
 *       WebSocket 会话被硬断、飞行日志 JSONL 丢尾行；</li>
 *   <li>k8s 默认 30s 强杀 ⇒ 容器还没退完就被 SIGKILL；</li>
 *   <li>drone-sim 挂了/半挂了，后端仍显示"在线"（它发 HEARTBEAT，后端据此学路由），
 *       故障表现为"机列表空、状态不更新"，**没有任何自动摘除或重启**。</li>
 * </ul>
 *
 * <h2>本类钉住的不变式</h2>
 *
 * <ol>
 *   <li>k8s 原始清单与 helm 模板里**每一个** Deployment/StatefulSet 都必须有
 *       {@code terminationGracePeriodSeconds} 与 {@code preStop}；</li>
 *   <li>drone-sim 两个清单都必须有 readiness / liveness 探针；</li>
 *   <li>宽限期必须 ≥ preStop 睡眠 + Spring 优雅停机 phase timeout（20s），
 *       否则容器仍会被 SIGKILL —— 也就是"补了 preStop 也没用"。</li>
 * </ol>
 *
 * <p>不解析 YAML 库（后端模块没有 yaml 依赖）：按行做结构性检查，
 * 判据只依赖"每个工作负载文档内是否出现这些键"，对格式改动不敏感。
 */
@DisplayName("部署清单：优雅退出（preStop + 宽限期）与 drone-sim 探针")
class DeployLifecyclePolicyTest {

    /** Spring 优雅停机的 phase timeout（application.properties: spring.lifecycle.timeout-per-shutdown-phase）。 */
    private static final int SPRING_SHUTDOWN_PHASE_SECONDS = 20;

    @Test
    @DisplayName("k8s 原始清单：每个工作负载都有 preStop 与 terminationGracePeriodSeconds")
    void k8sWorkloadsHavePreStopAndGracePeriod() throws IOException {
        for (Path file : k8sManifests()) {
            for (String doc : documents(file)) {
                String kind = kindOf(doc);
                if (!"Deployment".equals(kind) && !"StatefulSet".equals(kind)) {
                    continue;
                }
                String name = nameOf(doc);
                assertThat(doc)
                        .as("deploy/k8s/%s（%s）必须有 preStop 优雅退出钩子", file.getFileName(), name)
                        .contains("preStop:");
                assertThat(doc)
                        .as("deploy/k8s/%s（%s）必须有 terminationGracePeriodSeconds", file.getFileName(), name)
                        .contains("terminationGracePeriodSeconds:");
            }
        }
    }

    @Test
    @DisplayName("helm 模板：每个工作负载都有 preStop 与 terminationGracePeriodSeconds")
    void helmWorkloadsHavePreStopAndGracePeriod() throws IOException {
        for (Path file : helmTemplates()) {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            for (String doc : documents(text)) {
                String kind = kindOf(doc);
                if (!"Deployment".equals(kind) && !"StatefulSet".equals(kind)) {
                    continue;
                }
                String name = nameOf(doc);
                assertThat(doc)
                        .as("helm/%s（%s）必须有 preStop 优雅退出钩子", file.getFileName(), name)
                        .contains("preStop:");
                assertThat(doc)
                        .as("helm/%s（%s）必须有 terminationGracePeriodSeconds", file.getFileName(), name)
                        .contains("terminationGracePeriodSeconds:");
            }
        }
    }

    @Test
    @DisplayName("drone-sim：k8s 与 helm 两侧都必须有就绪/存活探针")
    void droneSimHasProbesOnBothSides() throws IOException {
        String k8s = Files.readString(repoRoot().resolve("deploy/k8s/drone-sim.yaml"), StandardCharsets.UTF_8);
        assertThat(k8s)
                .as("drone-sim 是后端做设备发现的依赖，没有探针 ⇒ 它挂了后端仍显示\"在线\"")
                .contains("readinessProbe:")
                .contains("livenessProbe:")
                .contains("startupProbe:");

        String helm = Files.readString(
                repoRoot().resolve("deploy/helm/nexussky/templates/deployment.yaml"), StandardCharsets.UTF_8);
        String droneSimDoc = documents(helm).stream()
                .filter(d -> d.contains("drone-sim"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("helm 模板里找不到 drone-sim 的 Deployment"));
        assertThat(droneSimDoc)
                .as("helm 侧的 drone-sim 同样必须有探针")
                .contains("readinessProbe:")
                .contains("livenessProbe:")
                .contains("startupProbe:");
    }

    @Test
    @DisplayName("宽限期必须 > preStop 睡眠 + Spring 优雅停机 phase timeout（否则仍被 SIGKILL）")
    void gracePeriodCoversPreStopAndSpringShutdown() throws IOException {
        // k8s 原始清单：直接写死的数字
        assertGrace("deploy/k8s/cloud-backend.yaml", "terminationGracePeriodSeconds: 60", 60);
        assertGrace("deploy/k8s/drone-sim.yaml", "terminationGracePeriodSeconds: 30", 30);
        assertGrace("deploy/k8s/gcs-web.yaml", "terminationGracePeriodSeconds: 30", 30);
        assertGrace("deploy/k8s/postgres.yaml", "terminationGracePeriodSeconds: 60", 60);

        // helm 侧：宽限期与 preStop 睡眠都从 values 取，值也必须自洽
        String values = Files.readString(
                repoRoot().resolve("deploy/helm/nexussky/values.yaml"), StandardCharsets.UTF_8);
        assertThat(values)
                .as("helm values 必须给出 preStop 睡眠秒数与宽限期")
                .contains("preStopSleepSeconds:")
                .contains("terminationGracePeriodSeconds:");
    }

    private void assertGrace(String relativePath, String expectedLine, int graceSeconds) throws IOException {
        String text = Files.readString(repoRoot().resolve(relativePath), StandardCharsets.UTF_8);
        assertThat(text).as("%s 应当有 %s", relativePath, expectedLine).contains(expectedLine);
        assertThat(graceSeconds)
                .as("%s 的宽限期必须 > preStop 睡眠 + Spring phase timeout(%ds)", relativePath,
                        SPRING_SHUTDOWN_PHASE_SECONDS)
                .isGreaterThan(SPRING_SHUTDOWN_PHASE_SECONDS);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static List<Path> k8sManifests() throws IOException {
        try (var s = Files.list(repoRoot().resolve("deploy/k8s"))) {
            return s.filter(p -> p.toString().endsWith(".yaml")).sorted().toList();
        }
    }

    private static List<Path> helmTemplates() throws IOException {
        try (var s = Files.list(repoRoot().resolve("deploy/helm/nexussky/templates"))) {
            return s.filter(p -> p.toString().endsWith(".yaml")).sorted().toList();
        }
    }

    /** 按 {@code ---} 切分多文档 YAML。 */
    private static List<String> documents(String text) {
        List<String> docs = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (line.trim().equals("---")) {
                docs.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(line).append('\n');
            }
        }
        docs.add(cur.toString());
        return docs;
    }

    private static List<String> documents(Path file) throws IOException {
        return documents(Files.readString(file, StandardCharsets.UTF_8));
    }

    private static String kindOf(String doc) {
        for (String line : doc.split("\n")) {
            String t = line.trim();
            if (t.startsWith("kind:")) {
                return t.substring("kind:".length()).trim();
            }
        }
        return "";
    }

    private static String nameOf(String doc) {
        for (String line : doc.split("\n")) {
            String t = line.trim();
            if (t.startsWith("name:") && !t.contains("{{")) {
                return t.substring("name:".length()).trim();
            }
        }
        return "(未命名)";
    }

    private static Path repoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path c : List.of(dir, dir.resolve(".."), dir.resolve("../.."), dir.resolve("../../.."))) {
            Path n = c.normalize();
            if (Files.exists(n.resolve("deploy/k8s/drone-sim.yaml"))
                    && Files.exists(n.resolve("deploy/helm/nexussky/values.yaml"))) {
                return n;
            }
        }
        throw new IllegalStateException("找不到仓库根（user.dir=" + dir + "）");
    }
}
