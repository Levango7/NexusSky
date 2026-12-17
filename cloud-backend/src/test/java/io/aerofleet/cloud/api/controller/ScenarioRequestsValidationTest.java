package io.aerofleet.cloud.api.controller;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V43 三类写请求的 JSR-303 约束，以及 Controller 入口确实带 {@code @Valid}。
 * 此前裸 Map 在服务层强转，缺字段/类型错会 500；现在统一 400。
 */
@DisplayName("ScenarioRequests JSR-303 约束 + 入口 @Valid")
class ScenarioRequestsValidationTest {

    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        validator = Validation.buildDefaultValidatorFactory().getValidator();
    }

    private static Set<ConstraintViolation<?>> violations(Object req) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        Set<ConstraintViolation<?>> out = (Set) validator.validate(req);
        return out;
    }

    private static Set<String> paths(Set<ConstraintViolation<?>> violations) {
        return violations.stream()
                .map(v -> v.getPropertyPath().toString())
                .collect(java.util.stream.Collectors.toSet());
    }

    @Test
    @DisplayName("BalconyDropPoint：缺失/越界字段逐项拒绝")
    void balconyChecks() {
        assertThat(paths(violations(new ScenarioRequests.BalconyDropPoint(
                " ", null, 91.0, 181.0, null, null, null, null, null))))
                .containsExactlyInAnyOrder("buildingId", "floor", "lat", "lon", "altM");
    }

    @Test
    @DisplayName("AgriSupply：supplyType/action/quantity/unit 必填")
    void agriChecks() {
        assertThat(paths(violations(new ScenarioRequests.AgriSupply(
                null, "", null, " ", null, null, null, null))))
                .containsExactlyInAnyOrder("supplyType", "action", "quantity", "unit");
    }

    @Test
    @DisplayName("EmergencyRole：sysid 必填且必须为正、role 必填")
    void emergencyChecks() {
        assertThat(paths(violations(new ScenarioRequests.EmergencyRole(
                0, " ", null, null, null, null, null))))
                .containsExactlyInAnyOrder("sysid", "role");
    }

    @Test
    @DisplayName("三个 create 入口都带 @Valid（否则注解不执行）")
    void controllerEntriesAreAnnotatedValid() throws Exception {
        for (String name : new String[]{"createBalconyDropPoint", "createAgriSupply",
                "createEmergencyRole"}) {
            Method method = java.util.Arrays.stream(ScenarioRegistryController.class.getMethods())
                    .filter(m -> m.getName().equals(name))
                    .findFirst().orElseThrow();
            Parameter body = method.getParameters()[0];
            assertThat(body.isAnnotationPresent(jakarta.validation.Valid.class))
                    .as(name + " 没有 @Valid")
                    .isTrue();
        }
    }
}
