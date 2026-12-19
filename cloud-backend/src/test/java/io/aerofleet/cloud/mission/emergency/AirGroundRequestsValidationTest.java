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
 * {@link AirGroundRequests} 约束契约：侦察触发、PTZ 联动、协同启动。
 */
@DisplayName("AirGroundRequests JSR-303 约束")
class AirGroundRequestsValidationTest {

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
    @DisplayName("Recon：坐标范围校验，其余字段可空")
    void reconChecks() {
        assertThat(paths(new AirGroundRequests.Recon(
                null, null, null, null, null, null, 91.0, -181.0, null, null)))
                .containsExactlyInAnyOrder("lat", "lon");
        assertThat(paths(new AirGroundRequests.Recon(
                "evt-1", "cam-001", "前门摄像头", "FIRE", "CRITICAL", "d",
                30.5, 114.3, 0.0, 1695000000000L)))
                .isEmpty();
    }

    @Test
    @DisplayName("Recon：字段长度上限")
    void reconSizeChecks() {
        assertThat(paths(new AirGroundRequests.Recon(
                "e".repeat(65), "s".repeat(129), "n".repeat(129), "t".repeat(33),
                "v".repeat(33), "z".repeat(2001), null, null, null, null)))
                .containsExactlyInAnyOrder("eventId", "sourceDeviceId", "sourceDeviceName",
                        "eventType", "severity", "description");
    }

    @Test
    @DisplayName("PtzTrack：坐标与置信度范围")
    void ptzTrackChecks() {
        assertThat(paths(new AirGroundRequests.PtzTrack(
                -91.0, 181.0, null, null, 1.5, null)))
                .containsExactlyInAnyOrder("lat", "lon", "confidence");
        assertThat(paths(new AirGroundRequests.PtzTrack(
                30.5, 114.3, 100.0, "PERSON", 0.85, 1)))
                .isEmpty();
    }

    @Test
    @DisplayName("Start：alarmEventId 必填")
    void startChecks() {
        assertThat(paths(new AirGroundRequests.Start(" "))).containsExactly("alarmEventId");
        assertThat(paths(new AirGroundRequests.Start("evt-uuid-001"))).isEmpty();
    }
}
