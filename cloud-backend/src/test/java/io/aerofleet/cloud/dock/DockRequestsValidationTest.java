package io.aerofleet.cloud.dock;

import com.fasterxml.jackson.databind.ObjectMapper;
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
 * {@link DockRequests} 约束契约：改归属、命令、OSD、定时任务创建/启停。
 */
@DisplayName("DockRequests JSR-303 约束")
class DockRequestsValidationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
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
    @DisplayName("AssignTenant：缺字段与显式 null 必须可区分")
    void assignTenantPresence() throws Exception {
        DockRequests.AssignTenant missing = MAPPER.readValue("{}", DockRequests.AssignTenant.class);
        assertThat(missing.tenantIdProvided()).isFalse();

        DockRequests.AssignTenant unassign = MAPPER.readValue(
                "{\"tenantId\":null}", DockRequests.AssignTenant.class);
        assertThat(unassign.tenantIdProvided()).isTrue();
        assertThat(unassign.tenantId()).isNull();

        DockRequests.AssignTenant text = MAPPER.readValue(
                "{\"tenantId\":\"2\"}", DockRequests.AssignTenant.class);
        assertThat(text.tenantId()).isEqualTo("2");

        DockRequests.AssignTenant number = MAPPER.readValue(
                "{\"tenantId\":2}", DockRequests.AssignTenant.class);
        assertThat(number.tenantId()).isEqualTo("2");
    }

    @Test
    @DisplayName("Command：method 必填")
    void commandChecks() {
        assertThat(paths(new DockRequests.Command(" "))).containsExactly("method");
        assertThat(paths(new DockRequests.Command("open_door"))).isEmpty();
    }

    @Test
    @DisplayName("Osd：sn 必填，batteryPct 需在 0..100")
    void osdChecks() {
        assertThat(paths(new DockRequests.Osd(" ", null, null, null, null)))
                .containsExactly("sn");
        assertThat(paths(new DockRequests.Osd("DOCK-1", "OPEN", 20.0, 101, null)))
                .containsExactly("batteryPct");
        assertThat(paths(new DockRequests.Osd("DOCK-1", "OPEN", 20.0, 86, 7)))
                .isEmpty();
    }

    @Test
    @DisplayName("CreateSchedule：name/cron 必填；waypoints/enabled 可空")
    void createScheduleChecks() {
        assertThat(paths(new DockRequests.CreateSchedule(" ", " ", null, null, null, null)))
                .containsExactlyInAnyOrder("name", "cron");
        assertThat(paths(new DockRequests.CreateSchedule("daily", "0 0 6 * * ?", null, null, null, null)))
                .isEmpty();
    }

    @Test
    @DisplayName("SetScheduleEnabled：enabled 可空（缺省为 true）")
    void setScheduleEnabledChecks() {
        assertThat(paths(new DockRequests.SetScheduleEnabled(null))).isEmpty();
    }
}
