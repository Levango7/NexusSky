package io.aerofleet.cloud.alarm;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AlarmRequests} 的 JSR-303 约束：字段可选但一旦提供就必须合法；
 * 批量确认的 eventIds 不能为空、元素不能空白。
 */
@DisplayName("AlarmRequests JSR-303 约束")
class AlarmRequestsValidationTest {

    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        validator = Validation.buildDefaultValidatorFactory().getValidator();
    }

    private static Set<String> paths(Object req) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        Set<ConstraintViolation<?>> violations = (Set) validator.validate(req);
        return violations.stream()
                .map(v -> v.getPropertyPath().toString())
                .collect(Collectors.toSet());
    }

    @Test
    @DisplayName("Event：空 body 合法（设备侧兼容），越界经纬度/非正时间戳拒绝")
    void eventChecks() {
        assertThat(paths(new AlarmRequests.Event(null, null, null, null, null,
                null, null, null, null, null))).isEmpty();

        assertThat(paths(new AlarmRequests.Event(null, null, null, null, null,
                null, 91.0, -181.0, null, 0L)))
                .containsExactlyInAnyOrder("lat", "lon", "timestampMs");
    }

    @Test
    @DisplayName("AckBatch：null/空列表拒绝；空白元素拒绝")
    void ackBatchChecks() {
        assertThat(paths(new AlarmRequests.AckBatch(null))).containsExactly("eventIds");
        assertThat(paths(new AlarmRequests.AckBatch(List.of()))).containsExactly("eventIds");
        assertThat(paths(new AlarmRequests.AckBatch(List.of("a", " "))))
                .anyMatch(p -> p.startsWith("eventIds"));
    }

    @Test
    @DisplayName("Rule：droneCount<1、越界目标经纬度、非正半径/高度拒绝")
    void ruleChecks() {
        assertThat(paths(new AlarmRequests.Rule(null, null, null, null, null, null,
                null, 0, 91.0, -181.0, 0.0, -1.0, null)))
                .containsExactlyInAnyOrder("droneCount", "targetLat", "targetLon",
                        "targetRadiusM", "altitudeM");
    }
}
