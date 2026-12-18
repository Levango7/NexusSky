package io.aerofleet.cloud.autodispatch;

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
 * {@link AutoDispatchRequests} 约束：trigger 的经纬度硬必填（0,0 不是合法出警点）；
 * config 仍是字段级合并（全空合法），但提供了就必须在范围内。
 */
@DisplayName("AutoDispatchRequests JSR-303 约束")
class AutoDispatchRequestsValidationTest {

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
    @DisplayName("Trigger：缺经纬度/越界/非正机数拒绝")
    void triggerChecks() {
        assertThat(paths(new AutoDispatchRequests.Trigger(null, null, null, null)))
                .containsExactlyInAnyOrder("lat", "lon");
        assertThat(paths(new AutoDispatchRequests.Trigger(91.0, -181.0, null, 0)))
                .containsExactlyInAnyOrder("lat", "lon", "droneCount");
    }

    @Test
    @DisplayName("Config：空 body 合法（字段级合并）；越界电池/非正配置拒绝")
    void configChecks() {
        assertThat(paths(new AutoDispatchRequests.Config(
                null, null, null, null, null, null))).isEmpty();

        assertThat(paths(new AutoDispatchRequests.Config(
                null, 101, 0, -1, 0, 0)))
                .containsExactlyInAnyOrder("minBatteryPct", "maxDispatchDistanceM",
                        "defaultDroneCount", "hoverAltitudeM", "hoverDurationSec");
    }
}
