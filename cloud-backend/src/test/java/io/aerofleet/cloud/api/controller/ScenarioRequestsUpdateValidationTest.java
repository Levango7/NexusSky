package io.aerofleet.cloud.api.controller;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ScenarioRequests} 三个部分更新 DTO：约束与 toMap 语义。
 */
@DisplayName("ScenarioRequests 更新 DTO 约束与 toMap")
class ScenarioRequestsUpdateValidationTest {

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
    @DisplayName("三个 update DTO 允许全字段为 null（部分更新）")
    void allNullsAllowed() {
        assertThat(paths(new ScenarioRequests.BalconyDropPointUpdate(
                null, null, null, null, null, null, null, null, null))).isEmpty();
        assertThat(paths(new ScenarioRequests.AgriSupplyUpdate(
                null, null, null, null, null, null, null, null))).isEmpty();
        assertThat(paths(new ScenarioRequests.EmergencyRoleUpdate(
                null, null, null, null, null, null, null))).isEmpty();
    }

    @Test
    @DisplayName("提供字段时范围校验生效")
    void rangeChecks() {
        assertThat(paths(new ScenarioRequests.BalconyDropPointUpdate(
                "x".repeat(65), -1, 91.0, -181.0, null, 0.0, 0L, -1L, "s".repeat(33))))
                .containsExactlyInAnyOrder("buildingId", "floor", "lat", "lon",
                        "maxPayloadKg", "allowedFromMs", "allowedToMs", "status");
        assertThat(paths(new ScenarioRequests.EmergencyRoleUpdate(
                0, "r".repeat(65), null, null, null, null, null)))
                .containsExactlyInAnyOrder("sysid", "role");
    }

    @Test
    @DisplayName("toMap 只输出非 null 字段（避免把未提供字段写成 NULL）")
    void toMapOmitsNulls() {
        Map<String, Object> balcony = new ScenarioRequests.BalconyDropPointUpdate(
                null, 13, null, null, null, null, null, null, null).toMap();
        assertThat(balcony).containsExactlyEntriesOf(Map.of("floor", 13));

        Map<String, Object> agri = new ScenarioRequests.AgriSupplyUpdate(
                null, "USE", 1.5, null, null, null, null, null).toMap();
        assertThat(agri).containsOnlyKeys("action", "quantity");

        Map<String, Object> role = new ScenarioRequests.EmergencyRoleUpdate(
                null, null, "plan-1", null, null, 2, null).toMap();
        assertThat(role).containsOnlyKeys("planId", "seq");
    }
}
