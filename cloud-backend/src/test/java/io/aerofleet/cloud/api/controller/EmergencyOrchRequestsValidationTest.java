package io.aerofleet.cloud.api.controller;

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
 * {@link EmergencyOrchRequests} 约束契约：启动/重规划/优先级调整。
 */
@DisplayName("EmergencyOrchRequests JSR-303 约束")
class EmergencyOrchRequestsValidationTest {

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
    @DisplayName("Start：droneIds 元素必须为正")
    void startDroneIdChecks() {
        assertThat(paths(new EmergencyOrchRequests.Start(0, 1, 2, 3, List.of(1, 0, -2))))
                .anyMatch(p -> p.startsWith("droneIds"));
        assertThat(paths(new EmergencyOrchRequests.Start(null, null, null, null, List.of(1, 2))))
                .isEmpty();
    }

    @Test
    @DisplayName("Start：全字段可空（缺省值由控制器按端点补齐）")
    void startAllowsAllNull() {
        assertThat(paths(new EmergencyOrchRequests.Start(null, null, null, null, null))).isEmpty();
    }

    @Test
    @DisplayName("Replan：reason 长度上限")
    void replanSizeChecks() {
        assertThat(paths(new EmergencyOrchRequests.Replan("x".repeat(2001))))
                .containsExactly("reason");
        assertThat(paths(new EmergencyOrchRequests.Replan(null))).isEmpty();
    }

    @Test
    @DisplayName("AdjustPriority：reason 长度上限，taskId/priority 可空")
    void adjustPriorityChecks() {
        assertThat(paths(new EmergencyOrchRequests.AdjustPriority(null, null, "x".repeat(2001))))
                .containsExactly("reason");
        assertThat(paths(new EmergencyOrchRequests.AdjustPriority(1L, 2, "ok"))).isEmpty();
    }
}
