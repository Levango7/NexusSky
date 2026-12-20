package io.aerofleet.cloud.telemetry;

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
 * {@link EnvOverrideRequests} 约束契约：风场/天气/告警阈值覆写。
 */
@DisplayName("EnvOverrideRequests JSR-303 约束")
class EnvOverrideRequestsValidationTest {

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
    @DisplayName("Wind：speedMps ∈ [0,50]、directionDeg ∈ [0,360) 且必填")
    void windChecks() {
        assertThat(paths(new EnvOverrideRequests.Wind(null, null)))
                .containsExactlyInAnyOrder("speedMps", "directionDeg");
        assertThat(paths(new EnvOverrideRequests.Wind(51.0, 360.0)))
                .containsExactlyInAnyOrder("speedMps", "directionDeg");
        assertThat(paths(new EnvOverrideRequests.Wind(-1.0, -1.0)))
                .containsExactlyInAnyOrder("speedMps", "directionDeg");
        assertThat(paths(new EnvOverrideRequests.Wind(8.5, 359.9))).isEmpty();
    }

    @Test
    @DisplayName("Weather：weatherCode ∈ [0,4]、rainRate ∈ [0,255] 且必填")
    void weatherChecks() {
        assertThat(paths(new EnvOverrideRequests.Weather(null, null)))
                .containsExactlyInAnyOrder("weatherCode", "rainRate");
        assertThat(paths(new EnvOverrideRequests.Weather(5, -1)))
                .containsExactlyInAnyOrder("weatherCode", "rainRate");
        assertThat(paths(new EnvOverrideRequests.Weather(4, 255))).isEmpty();
    }

    @Test
    @DisplayName("Thresholds：两字段必填且非负（交叉校验在控制器）")
    void thresholdsChecks() {
        assertThat(paths(new EnvOverrideRequests.Thresholds(null, null)))
                .containsExactlyInAnyOrder("windWarnMps", "windCritMps");
        assertThat(paths(new EnvOverrideRequests.Thresholds(-1.0, 12.0)))
                .containsExactly("windWarnMps");
        assertThat(paths(new EnvOverrideRequests.Thresholds(8.0, 12.0))).isEmpty();
    }
}
