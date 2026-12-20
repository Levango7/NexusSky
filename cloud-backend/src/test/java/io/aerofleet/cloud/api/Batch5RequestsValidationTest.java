package io.aerofleet.cloud.api;

import io.aerofleet.cloud.api.controller.SatLinkRequests;
import io.aerofleet.cloud.autodispatch.VoiceIntercomRequests;
import io.aerofleet.cloud.license.LicenseRequests;
import io.aerofleet.cloud.scenario.ScenarioLaunchRequests;
import io.aerofleet.cloud.uspace.UspaceRequests;
import io.aerofleet.cloud.webhook.WebhookRequests;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批5 六个写请求 DTO 的约束契约。
 */
@DisplayName("批5 写请求 DTO 约束")
class Batch5RequestsValidationTest {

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
    @DisplayName("SatLink Strategy：strategy 可空（缺省文案由控制器保留）")
    void satLinkStrategy() {
        assertThat(paths(new SatLinkRequests.Strategy(null))).isEmpty();
        assertThat(paths(new SatLinkRequests.Strategy("NEAR_FIRST"))).isEmpty();
    }

    @Test
    @DisplayName("VoiceIntercom Broadcast：text/volume 可空（服务层校验文本）")
    void voiceIntercomBroadcast() {
        assertThat(paths(new VoiceIntercomRequests.Broadcast(null, null))).isEmpty();
        assertThat(paths(new VoiceIntercomRequests.Broadcast("hello", 5))).isEmpty();
    }

    @Test
    @DisplayName("License Activate：缺参允许进入控制器，由其返回 success=false")
    void licenseActivateAllowsNulls() {
        assertThat(paths(new LicenseRequests.Activate(null, null, null))).isEmpty();
    }

    @Test
    @DisplayName("Uspace FlightAuthorization：lat/lon 必填且范围合法")
    void uspaceFlightAuthorization() {
        assertThat(paths(new UspaceRequests.FlightAuthorization(null, null, null)))
                .containsExactlyInAnyOrder("lat", "lon");
        assertThat(paths(new UspaceRequests.FlightAuthorization(91.0, -181.0, "uas-1")))
                .containsExactlyInAnyOrder("lat", "lon");
        assertThat(paths(new UspaceRequests.FlightAuthorization(22.5, 113.9, "uas-1")))
                .isEmpty();
    }

    @Test
    @DisplayName("ScenarioLaunch Launch：lat/lon/overrides 均可空")
    void scenarioLaunchAllowsNulls() {
        assertThat(paths(new ScenarioLaunchRequests.Launch(null, null, null))).isEmpty();
        assertThat(paths(new ScenarioLaunchRequests.Launch(39.9, 116.3, Map.of("droneCount", 2))))
                .isEmpty();
    }

    @Test
    @DisplayName("Webhook Register：url 必填，secret/events 可空（events 由控制器校验）")
    void webhookRegister() {
        assertThat(paths(new WebhookRequests.Register(" ", null, null))).containsExactly("url");
        assertThat(paths(new WebhookRequests.Register("https://example.com/hook", "s", List.of("a"))))
                .isEmpty();
    }
}
