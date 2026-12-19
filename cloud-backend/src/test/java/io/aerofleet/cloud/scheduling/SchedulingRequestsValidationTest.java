package io.aerofleet.cloud.scheduling;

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
 * {@link SchedulingRequests} 约束契约：冲突检测必填字段、空域预约必填字段。
 */
@DisplayName("SchedulingRequests JSR-303 约束")
class SchedulingRequestsValidationTest {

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
    @DisplayName("ConflictCheck：十个字段全部必填")
    void conflictCheckRequired() {
        assertThat(paths(new SchedulingRequests.ConflictCheck(
                null, null, null, null, null, null, null, null, null, null)))
                .containsExactlyInAnyOrder("lat1", "lon1", "alt1", "v1", "h1",
                        "lat2", "lon2", "alt2", "v2", "h2");
        assertThat(paths(new SchedulingRequests.ConflictCheck(
                30.0, 120.0, 100.0, 10.0, 0.0, 30.001, 120.0, 100.0, 10.0, 90.0)))
                .isEmpty();
    }

    @Test
    @DisplayName("ConflictCheck：缺单个字段只报该字段")
    void conflictCheckSingleMissing() {
        assertThat(paths(new SchedulingRequests.ConflictCheck(
                30.0, 120.0, 100.0, 10.0, 0.0, 30.001, 120.0, 100.0, 10.0, null)))
                .containsExactly("h2");
    }

    @Test
    @DisplayName("Reservation：七个字段全部必填")
    void reservationRequired() {
        assertThat(paths(new SchedulingRequests.Reservation(
                null, null, null, null, null, null, null)))
                .containsExactlyInAnyOrder("sysid", "lat", "lon", "alt",
                        "startTime", "endTime", "radius");
        assertThat(paths(new SchedulingRequests.Reservation(
                1, 30.0, 120.0, 100.0, 0.0, 1000.0, 50.0)))
                .isEmpty();
    }

    @Test
    @DisplayName("Reservation：缺 sysid 只报该字段")
    void reservationSingleMissing() {
        assertThat(paths(new SchedulingRequests.Reservation(
                null, 30.0, 120.0, 100.0, 0.0, 1000.0, 50.0)))
                .containsExactly("sysid");
    }
}
