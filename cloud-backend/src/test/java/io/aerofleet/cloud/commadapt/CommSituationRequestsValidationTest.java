package io.aerofleet.cloud.commadapt;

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
 * {@link CommSituationRequests} 约束契约：链路切换必填、配置更新全字段可空。
 */
@DisplayName("CommSituationRequests JSR-303 约束")
class CommSituationRequestsValidationTest {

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
    @DisplayName("SwitchLink：targetLink 必填")
    void switchLinkRequired() {
        assertThat(paths(new CommSituationRequests.SwitchLink(" "))).containsExactly("targetLink");
        assertThat(paths(new CommSituationRequests.SwitchLink(null))).containsExactly("targetLink");
        assertThat(paths(new CommSituationRequests.SwitchLink("SATELLITE"))).isEmpty();
    }

    @Test
    @DisplayName("UpdateConfig：部分更新允许全字段为 null")
    void updateConfigAllowsNulls() {
        assertThat(paths(new CommSituationRequests.UpdateConfig(null, null, null, null, null)))
                .isEmpty();
        assertThat(paths(new CommSituationRequests.UpdateConfig(70, 50, 5000L, false, 10000L)))
                .isEmpty();
    }
}
