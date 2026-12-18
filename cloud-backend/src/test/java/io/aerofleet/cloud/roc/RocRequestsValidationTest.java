package io.aerofleet.cloud.roc;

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
 * {@link RocRequests} 约束契约：五个写端点的必填/范围/元素校验。
 */
@DisplayName("RocRequests JSR-303 约束")
class RocRequestsValidationTest {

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
    @DisplayName("CreateSeat：operatorName 必填且不超长")
    void createSeatChecks() {
        assertThat(paths(new RocRequests.CreateSeat(" "))).containsExactly("operatorName");
        assertThat(paths(new RocRequests.CreateSeat("x".repeat(65)))).containsExactly("operatorName");
    }

    @Test
    @DisplayName("BindFleet：空列表合法（清空），非正 sysid 拒绝")
    void bindFleetChecks() {
        assertThat(paths(new RocRequests.BindFleet(List.of()))).isEmpty();
        assertThat(paths(new RocRequests.BindFleet(List.of(9, 0)))).anyMatch(
                p -> p.startsWith("sysids"));
    }

    @Test
    @DisplayName("BatchCommand：action 必填，非正 sysid 拒绝")
    void batchCommandChecks() {
        assertThat(paths(new RocRequests.BatchCommand(" ", List.of(9))))
                .containsExactly("action");
        assertThat(paths(new RocRequests.BatchCommand("arm", List.of(-1)))).anyMatch(
                p -> p.startsWith("sysids"));
    }

    @Test
    @DisplayName("ReportIncident：经纬度必填/越界与 priority 必填拒绝")
    void reportIncidentChecks() {
        assertThat(paths(new RocRequests.ReportIncident(null, null, " ", null)))
                .containsExactlyInAnyOrder("lat", "lon", "priority");
        assertThat(paths(new RocRequests.ReportIncident(91.0, -181.0, "P1", null)))
                .containsExactlyInAnyOrder("lat", "lon");
    }

    @Test
    @DisplayName("Dispatch：holdSec 可空，提供必须为正")
    void dispatchChecks() {
        assertThat(paths(new RocRequests.Dispatch(null))).isEmpty();
        assertThat(paths(new RocRequests.Dispatch(0.0))).containsExactly("holdSec");
    }
}
