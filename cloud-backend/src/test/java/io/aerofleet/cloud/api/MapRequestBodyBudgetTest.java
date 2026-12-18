package io.aerofleet.cloud.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 裸 Map 请求体的预算棘轮：只许减，不许增。
 * <p>
 * 2026-12-16 审计时全仓还有 ~70 个 {@code @RequestBody Map<String,Object>}：
 * 字段缺失/类型错会在 controller/service 里变成 NPE/ClassCastException → 500。
 * 已先转 {@code DockRegisterRequest} 与 V43 三类场景写请求；其余按批次转 DTO。
 * <p>
 * 这个测试不假装全部 DTO 化已完成：它只保证<b>新端点不再扩大裸 Map 面积</b>。
 * 转完一个就把 {@link #BUDGET} 减一；加新端点请写 DTO，不要抬预算。
 */
@DisplayName("裸 Map 请求体预算棘轮")
class MapRequestBodyBudgetTest {

    /** 当前允许的裸 Map 请求体数量；只能下调。 */
    private static final int BUDGET = 63;

    private static final Pattern RAW_MAP_BODY = Pattern.compile(
            "@RequestBody\\s+(?:java\\.util\\.)?Map\\s*<");

    private static int countRawMapBodies() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            List<Path> javaFiles = files
                    .filter(p -> p.toString().endsWith(".java"))
                    .toList();
            int count = 0;
            for (Path file : javaFiles) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                var matcher = RAW_MAP_BODY.matcher(text);
                while (matcher.find()) {
                    count++;
                }
            }
            return count;
        }
    }

    @Test
    @DisplayName("裸 @RequestBody Map 数量不超过预算（新增端点请用 DTO）")
    void rawMapBodyCountDoesNotGrow() throws IOException {
        int actual = countRawMapBodies();
        assertThat(actual)
                .as("裸 Map 请求体 = %d > 预算 %d：新端点请定义 DTO；"
                        + "若已转换旧端点，请把 BUDGET 下调到实测值", actual, BUDGET)
                .isLessThanOrEqualTo(BUDGET);
    }
}
