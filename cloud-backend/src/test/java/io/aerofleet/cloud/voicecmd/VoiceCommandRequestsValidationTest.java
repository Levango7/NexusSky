package io.aerofleet.cloud.voicecmd;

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
 * {@link VoiceCommandRequests} 约束契约：语音解析/播报 text 必填与长度上限。
 */
@DisplayName("VoiceCommandRequests JSR-303 约束")
class VoiceCommandRequestsValidationTest {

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
    @DisplayName("ParseRequest：空白 text 违规，正常文本通过")
    void parseTextChecks() {
        assertThat(paths(new VoiceCommandRequests.ParseRequest(" "))).containsExactly("text");
        assertThat(paths(new VoiceCommandRequests.ParseRequest(null))).containsExactly("text");
        assertThat(paths(new VoiceCommandRequests.ParseRequest("起飞"))).isEmpty();
    }

    @Test
    @DisplayName("ParseRequest：恰好 500 字通过，501 字违规（闭区间）")
    void parseLengthBoundary() {
        assertThat(paths(new VoiceCommandRequests.ParseRequest(
                "a".repeat(VoiceCommandController.MAX_TEXT_CHARS)))).isEmpty();
        assertThat(paths(new VoiceCommandRequests.ParseRequest(
                "a".repeat(VoiceCommandController.MAX_TEXT_CHARS + 1)))).containsExactly("text");
    }

    @Test
    @DisplayName("BroadcastRequest：text 必填，无长度上限")
    void broadcastChecks() {
        assertThat(paths(new VoiceCommandRequests.BroadcastRequest(""))).containsExactly("text");
        assertThat(paths(new VoiceCommandRequests.BroadcastRequest("x".repeat(2000)))).isEmpty();
    }
}
