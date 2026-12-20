package io.aerofleet.cloud.api.controller;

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
 * {@link HardwareRequests} 约束契约：雷达/动力配置必填字段与 sysid 范围。
 */
@DisplayName("HardwareRequests JSR-303 约束")
class HardwareRequestsValidationTest {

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
    @DisplayName("RadarConfig：九个字段必填，sysid 需在 1..255")
    void radarChecks() {
        assertThat(paths(new HardwareRequests.RadarConfig(
                null, null, null, null, null, null, null, null, null)))
                .containsExactlyInAnyOrder("sysid", "mode", "azimCenter", "azimWidth",
                        "elevCenter", "beamWidth", "range", "scanPeriodMs");
        assertThat(paths(new HardwareRequests.RadarConfig(
                0, "SECTOR", 0.0, 60.0, 0.0, 20.0, 1000.0, 1000, null)))
                .containsExactly("sysid");
        assertThat(paths(new HardwareRequests.RadarConfig(
                256, "SECTOR", 0.0, 60.0, 0.0, 20.0, 1000.0, 1000, true)))
                .containsExactly("sysid");
        assertThat(paths(new HardwareRequests.RadarConfig(
                1, "SECTOR", 0.0, 60.0, 0.0, 20.0, 1000.0, 1000, null)))
                .isEmpty();
    }

    @Test
    @DisplayName("RotorConfig：六个字段全部必填")
    void rotorChecks() {
        assertThat(paths(new HardwareRequests.RotorConfig(
                null, null, null, null, null, null)))
                .containsExactlyInAnyOrder("sysid", "rotorCount", "diameter",
                        "pitch", "maxRpm", "airDensity");
        assertThat(paths(new HardwareRequests.RotorConfig(
                1, 4, 0.3, 0.1, 8000.0, 1.225)))
                .isEmpty();
    }
}
