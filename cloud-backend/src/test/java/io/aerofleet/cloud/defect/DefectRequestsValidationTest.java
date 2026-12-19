package io.aerofleet.cloud.defect;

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
 * {@link DefectRequests} 约束契约：缺陷立案、状态裁决、工单创建/流转/复检。
 */
@DisplayName("DefectRequests JSR-303 约束")
class DefectRequestsValidationTest {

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
    @DisplayName("CreateDefect：kind/lat/lon 必填，confidence 需在 0..1")
    void createDefectChecks() {
        assertThat(paths(new DefectRequests.CreateDefect(" ", null, null, null, null, null)))
                .containsExactlyInAnyOrder("kind", "lat", "lon");
        assertThat(paths(new DefectRequests.CreateDefect("INSULATOR", 91.0, -181.0, 1.5, null, null)))
                .containsExactlyInAnyOrder("lat", "lon", "confidence");
    }

    @Test
    @DisplayName("SetStatus：status 必填")
    void setStatusChecks() {
        assertThat(paths(new DefectRequests.SetStatus(" ", null)))
                .containsExactly("status");
    }

    @Test
    @DisplayName("CreateWorkOrder：defectIds 非空且元素为正")
    void createWorkOrderChecks() {
        assertThat(paths(new DefectRequests.CreateWorkOrder(null, null, null)))
                .containsExactly("defectIds");
        assertThat(paths(new DefectRequests.CreateWorkOrder(null, null, List.of())))
                .containsExactly("defectIds");
        assertThat(paths(new DefectRequests.CreateWorkOrder(null, null, List.of(1L, 0L))))
                .anyMatch(p -> p.startsWith("defectIds"));
    }

    @Test
    @DisplayName("Transition/Verify：action 必填、sysid 必填且为正")
    void transitionAndVerifyChecks() {
        assertThat(paths(new DefectRequests.Transition(" ", null))).containsExactly("action");
        assertThat(paths(new DefectRequests.Verify(null))).containsExactly("sysid");
        assertThat(paths(new DefectRequests.Verify(0))).containsExactly("sysid");
    }
}
