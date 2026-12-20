package io.aerofleet.cloud.route;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RouteTemplateRequests} 约束契约：模板生成与缺陷复检请求。
 */
@DisplayName("RouteTemplateRequests JSR-303 约束")
class RouteTemplateRequestsValidationTest {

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
    @DisplayName("Generate：type 必填")
    void generateTypeRequired() {
        assertThat(paths(new RouteTemplateRequests.Generate(
                " ", null, null, null, null, null, null, null, null, null, null, null)))
                .containsExactly("type");
        assertThat(paths(new RouteTemplateRequests.Generate(
                "tower", null, null, null, 60.0, 25.0, 4, 5.0, null, null, null, null)))
                .isEmpty();
    }

    @Test
    @DisplayName("Generate：towers 元素结构校验（towerNo 可空，lat/lon 必填）")
    void generateTowerNestedChecks() {
        assertThat(paths(new RouteTemplateRequests.Generate(
                "tower",
                List.of(new RouteTemplateRequests.Tower("T001", null, 113.0)),
                null, null, null, null, null, null, null, null, null, null)))
                .anyMatch(p -> p.equals("towers[0].lat"));

        assertThat(paths(new RouteTemplateRequests.Generate(
                "tower",
                Arrays.asList(new RouteTemplateRequests.Tower("T001", 22.5, 113.0), null),
                null, null, null, null, null, null, null, null, null, null)))
                .anyMatch(p -> p.startsWith("towers[1]"));
    }

    @Test
    @DisplayName("Generate：polygon/line 可为 null（按 type 选用），合法多边形通过")
    void generatePolygonChecks() {
        assertThat(paths(new RouteTemplateRequests.Generate(
                "solar",
                null,
                List.of(List.of(22.0, 113.0), List.of(22.0, 114.0),
                        List.of(23.0, 114.0), List.of(23.0, 113.0)),
                null, 60.0, null, null, null, 30.0, 0.0, null, null)))
                .isEmpty();
        assertThat(paths(new RouteTemplateRequests.Generate(
                "solar", null, null, null, null, null, null, null, null, null, null, null)))
                .isEmpty();
    }

    @Test
    @DisplayName("DefectRecheck：全字段可空（由服务校验至少一个条件）")
    void defectRecheckAllowsNulls() {
        assertThat(paths(new RouteTemplateRequests.DefectRecheck(
                null, null, null, null, null, null))).isEmpty();
        assertThat(paths(new RouteTemplateRequests.DefectRecheck(
                List.of("T001", "T002"), 7L, 50.0, 20.0, 4, 2.0))).isEmpty();
    }
}
