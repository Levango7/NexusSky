package io.aerofleet.cloud.mission.emergency;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link EmergencyCommandRequests} 约束契约：接报、研判、部署、执行、评估、关闭。
 */
@DisplayName("EmergencyCommandRequests JSR-303 约束")
class EmergencyCommandRequestsValidationTest {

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
    @DisplayName("Create：lat/lon 范围校验")
    void createCoordinateChecks() {
        assertThat(paths(new EmergencyCommandRequests.Create(
                null, null, 91.0, -181.0, null, null, null, null)))
                .containsExactlyInAnyOrder("lat", "lon");
        assertThat(paths(new EmergencyCommandRequests.Create(
                "火灾", "CRITICAL", 39.9, 116.3, 50.0, "d", "n", "c")))
                .isEmpty();
    }

    @Test
    @DisplayName("Create：字段长度上限")
    void createSizeChecks() {
        assertThat(paths(new EmergencyCommandRequests.Create(
                "x".repeat(65), "y".repeat(33), null, null, null,
                "z".repeat(4001), "n".repeat(129), "c".repeat(129))))
                .containsExactlyInAnyOrder("incidentType", "severity", "description",
                        "reporterName", "reporterContact");
    }

    @Test
    @DisplayName("Deploy：estimatedDurationMin 必须为正；其余字段可空")
    void deployChecks() {
        assertThat(paths(new EmergencyCommandRequests.Deploy(
                null, null, 0, null, null)))
                .containsExactly("estimatedDurationMin");
        assertThat(paths(new EmergencyCommandRequests.Deploy(
                null, null, -5, null, null)))
                .containsExactly("estimatedDurationMin");
        assertThat(paths(new EmergencyCommandRequests.Deploy(
                "plan", "default", null, "mesh", "op")))
                .isEmpty();
    }

    @Test
    @DisplayName("Assess/Evaluate/Close：结果与摘要长度上限")
    void resultSummarySizeChecks() {
        assertThat(paths(new EmergencyCommandRequests.Assess("x".repeat(4001), "o".repeat(129))))
                .containsExactlyInAnyOrder("assessmentResult", "operator");
        assertThat(paths(new EmergencyCommandRequests.Evaluate("x".repeat(4001), null)))
                .containsExactly("evaluationResult");
        assertThat(paths(new EmergencyCommandRequests.Close("x".repeat(4001), null)))
                .containsExactly("summary");
    }

    @Test
    @DisplayName("Execute：operator 可空（缺省 system）")
    void executeChecks() {
        assertThat(paths(new EmergencyCommandRequests.Execute(null))).isEmpty();
        assertThat(paths(new EmergencyCommandRequests.Execute("o".repeat(129))))
                .containsExactly("operator");
    }
}
