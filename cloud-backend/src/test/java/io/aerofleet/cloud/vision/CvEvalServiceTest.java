package io.aerofleet.cloud.vision;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CvEvalService} 评测指标层测试（F1）。
 * <p>
 * 覆盖：贪心一对一匹配、阈值边界、TP 上限约束、分母为零返回 null、
 * 滑动窗口淘汰、reset、source 过滤、p95 计算（spec §2.4 + §4.1）。
 */
@DisplayName("CvEvalService CV 评测指标层")
class CvEvalServiceTest {

    private CvEvalService newService() {
        return new CvEvalService(500, 5.0);
    }

    @Test
    @DisplayName("按 kind 记一帧：各自 greedy，聚合为两个 truth/tp/fp")
    void perKindGreedy() {
        CvEvalService svc = newService();
        // 真值：person 2、vehicle 1
        // 检出：person dist=3.0（阈值=5m → TP）、person dist=8.0（>5m → FP）、vehicle dist=2.0（TP）
        svc.record(1, "external",
                Map.of("person", 2, "vehicle", 1),
                List.of(new CvEvalService.KindDist(3.0, "person"),
                        new CvEvalService.KindDist(8.0, "person"),
                        new CvEvalService.KindDist(2.0, "vehicle")),
                10.0);

        // byKind：person TP=1 FP=1；vehicle TP=1 FP=0
        Map<String, Object> m = svc.metrics(null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byKind = (List<Map<String, Object>>) m.get("byKind");
        assertThat(byKind).hasSize(2);
        for (Map<String, Object> row : byKind) {
            if ("person".equals(row.get("kind"))) {
                assertThat(((Number) row.get("truePositives")).longValue()).isEqualTo(1L);
                assertThat(((Number) row.get("falsePositives")).longValue()).isEqualTo(1L);
            }
            if ("vehicle".equals(row.get("kind"))) {
                assertThat(((Number) row.get("truePositives")).longValue()).isEqualTo(1L);
                assertThat(((Number) row.get("falsePositives")).longValue()).isEqualTo(0L);
            }
        }
    }

    @Test
    @DisplayName("按 kind 记一帧：未计入真值的 kind 全部 FP，truth=0 也出行")
    void perKindUnknownDetectionIsAllFp() {
        CvEvalService svc = newService();
        svc.record(1, "pixels",
                Map.of(),
                List.of(new CvEvalService.KindDist(3.0, "blob"),
                        new CvEvalService.KindDist(8.0, "blob"),
                        new CvEvalService.KindDist(-1.0, "person")),
                10.0);

        Map<String, Object> m = svc.metrics(null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byKind = (List<Map<String, Object>>) m.get("byKind");
        Map<String, Boolean> seenFp = new java.util.HashMap<>();
        for (Map<String, Object> row : byKind) {
            seenFp.put((String) row.get("kind"), ((Number) row.get("falsePositives")).intValue() > 0);
        }
        assertThat(seenFp).containsEntry("blob", true).containsEntry("person", true);
        // 无真值帧 → recall 为 null
        assertThat(m.get("recall")).isNull();
    }

    @Test
    @DisplayName("空的 truthByKind / 空的 matches 不抛异常（空帧也是一种合法输入）")
    void perKindEmptyInput() {
        CvEvalService svc = newService();
        svc.record(1, "pixels", Map.of(), List.of(), 10.0);
        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("frames")).isEqualTo(1);
    }

    @Test
    @DisplayName("旧 record() 兼容：全部记 unknown，byKind 应只有 unknown 一行")
    void oldRecordCompatibility() {
        CvEvalService svc = newService();
        svc.record(1, "external", 2, List.of(3.0, 8.0), 10.0);
        Map<String, Object> m = svc.metrics(null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byKind = (List<Map<String, Object>>) m.get("byKind");
        assertThat(byKind).hasSize(1);
        assertThat(byKind.get(0).get("kind")).isEqualTo("unknown");
    }

    @Test
    @DisplayName("距离≤阈值 → TP；超阈值 → FP")
    void matchWithinThreshold() {
        CvEvalService svc = newService();
        svc.record(1, "external", 2, List.of(3.0, 8.0), 10.0);

        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("truePositives")).isEqualTo(1);
        assertThat(m.get("falsePositives")).isEqualTo(1);
        assertThat(m.get("truthTotal")).isEqualTo(2L);
        // 识别率 1/2，误检比 1/2
        assertThat(m.get("recall")).isEqualTo(0.5);
        assertThat(m.get("falseDetectionRatio")).isEqualTo(0.5);
    }

    @Test
    @DisplayName("恰好等于阈值 5m 记 TP（边界包含）")
    void thresholdBoundaryInclusive() {
        CvEvalService svc = newService();
        svc.record(1, "external", 1, List.of(5.0), 5.0);

        assertThat(svc.metrics(null).get("truePositives")).isEqualTo(1);
    }

    @Test
    @DisplayName("TP 上限 = 帧内真值数（一对一约束）：2 检出命中同一真值 → 1TP 1FP")
    void tpCappedAtTruthCount() {
        CvEvalService svc = newService();
        // 两个检出都在阈值内，但真值只有 1 个 → 最近的 TP，另一个 FP
        svc.record(1, "pixels", 1, List.of(2.0, 3.0), 10.0);

        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("truePositives")).isEqualTo(1);
        assertThat(m.get("falsePositives")).isEqualTo(1);
    }

    @Test
    @DisplayName("同一真值 id 被两个检出命中：只算 1 TP，另一个 FP（不再重复计 TP）")
    void duplicateTruthIdOnlyOneTp() {
        CvEvalService svc = newService();
        svc.record(1, "external",
                Map.of("person", 2),
                List.of(new CvEvalService.KindDist(2.0, "person", 1),
                        new CvEvalService.KindDist(3.0, "person", 1)),
                10.0);

        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("truePositives")).isEqualTo(1);
        assertThat(m.get("falsePositives")).isEqualTo(1);
        assertThat(m.get("truthTotal")).isEqualTo(2L);
    }

    @Test
    @DisplayName("不同真值 id 各命中一次：2 个 TP")
    void distinctTruthIdsBothTp() {
        CvEvalService svc = newService();
        svc.record(1, "external",
                Map.of("person", 2),
                List.of(new CvEvalService.KindDist(2.0, "person", 1),
                        new CvEvalService.KindDist(3.0, "person", 2)),
                10.0);

        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("truePositives")).isEqualTo(2);
        assertThat(m.get("falsePositives")).isEqualTo(0);
        assertThat(m.get("recall")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("重复真值 id 时仍按距离升序先到先得：最近的那个 TP")
    void duplicateTruthIdNearestWins() {
        CvEvalService svc = newService();
        svc.record(1, "external",
                Map.of("person", 1),
                List.of(new CvEvalService.KindDist(4.0, "person", 7),
                        new CvEvalService.KindDist(1.0, "person", 7)),
                10.0);

        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("truePositives")).isEqualTo(1);
        assertThat(m.get("falsePositives")).isEqualTo(1);
    }

    @Test
    @DisplayName("距离为负（真值不可用）→ FP")
    void negativeDistanceIsFalsePositive() {
        CvEvalService svc = newService();
        svc.record(1, "pixels", 1, List.of(-1.0), 10.0);

        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("truePositives")).isEqualTo(0);
        assertThat(m.get("falsePositives")).isEqualTo(1);
    }

    @Test
    @DisplayName("无真值帧 → recall 为 null（不显示 100% 假象）")
    void recallNullWhenNoTruth() {
        CvEvalService svc = newService();
        svc.record(1, "external", 0, List.of(), 5.0);

        assertThat(svc.metrics(null).get("recall")).isNull();
    }

    @Test
    @DisplayName("无检出 → 误检比为 null")
    void fdrNullWhenNoDetections() {
        CvEvalService svc = newService();
        svc.record(1, "external", 3, List.of(), 5.0);

        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("falseDetectionRatio")).isNull();
        assertThat(m.get("recall")).isEqualTo(0.0);
    }

    @Test
    @DisplayName("滑动窗口淘汰最旧帧")
    void windowEviction() {
        CvEvalService svc = new CvEvalService(3, 5.0);
        for (int i = 1; i <= 5; i++) {
            svc.record(i, "truth", 1, List.of(1.0), i);
        }

        Map<String, Object> m = svc.metrics(null);
        assertThat(m.get("frames")).isEqualTo(3);
        List<Map<String, Object>> perFrame = castList(m.get("perFrame"));
        // 最旧的 1/2 帧被淘汰，保留 3/4/5
        assertThat(perFrame.get(0).get("frameSeq")).isEqualTo(3L);
        assertThat(perFrame.get(2).get("frameSeq")).isEqualTo(5L);
    }

    @Test
    @DisplayName("reset 清空窗口")
    void resetClearsWindow() {
        CvEvalService svc = newService();
        svc.record(1, "truth", 1, List.of(1.0), 5.0);
        svc.reset();

        assertThat(svc.metrics(null).get("frames")).isEqualTo(0);
    }

    @Test
    @DisplayName("source 过滤只聚合指定源")
    void sourceFilter() {
        CvEvalService svc = newService();
        svc.record(1, "truth", 1, List.of(1.0), 5.0);
        svc.record(2, "pixels", 1, List.of(9.0), 20.0);

        Map<String, Object> m = svc.metrics("pixels");
        assertThat(m.get("frames")).isEqualTo(1);
        assertThat(m.get("falsePositives")).isEqualTo(1);
    }

    @Test
    @DisplayName("p95 取窗口内 95 分位延迟")
    void p95Calculation() {
        CvEvalService svc = newService();
        // 100 帧：延迟 1..100 ms，p95 = ceil(0.95*100)-1 = 94 → 第 95 小 = 95ms
        for (int i = 1; i <= 100; i++) {
            svc.record(i, "truth", 1, List.of(1.0), i);
        }

        assertThat(svc.metrics(null).get("latencyP95Ms")).isEqualTo(95.0);
    }

    @Test
    @DisplayName("reference 参考线（国网口径 85% / ≤15%）")
    void referenceLine() {
        CvEvalService svc = newService();
        @SuppressWarnings("unchecked")
        Map<String, Object> ref = (Map<String, Object>) svc.metrics(null).get("reference");
        assertThat(ref.get("recall")).isEqualTo(0.85);
        assertThat(ref.get("falseDetectionRatio")).isEqualTo(0.15);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        return (List<Map<String, Object>>) o;
    }
}
