package io.aerofleet.cloud.autodispatch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link VoiceIntercomController} 的 fail-closed 契约：
 * 当前未实现真实音频下行，启停与广播必须返回 501（不能 200 假成功），状态查询暴露 UNSUPPORTED。
 */
@DisplayName("VoiceIntercomController REST API（当前 fail-closed）")
class VoiceIntercomControllerTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        VoiceIntercomService service = new VoiceIntercomService();
        mockMvc = MockMvcBuilders.standaloneSetup(new VoiceIntercomController(service)).build();
    }

    @Test
    @DisplayName("POST start 返回 501 + UNSUPPORTED")
    void startReturnsNotImplemented() throws Exception {
        mockMvc.perform(post("/api/v1/voice-intercom/1/start"))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.status").value("UNSUPPORTED"))
                .andExpect(jsonPath("$.message").value(
                        "voice intercom downlink is not implemented"));
    }

    @Test
    @DisplayName("POST stop 返回 501 + UNSUPPORTED")
    void stopReturnsNotImplemented() throws Exception {
        mockMvc.perform(post("/api/v1/voice-intercom/1/stop"))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.status").value("UNSUPPORTED"));
    }

    @Test
    @DisplayName("GET status 返回 200 + UNSUPPORTED，不伪造 ACTIVE")
    void statusReturnsUnsupported() throws Exception {
        mockMvc.perform(get("/api/v1/voice-intercom/1/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNSUPPORTED"));
    }

    @Test
    @DisplayName("POST broadcast 返回 501，明确 no audio was sent")
    void broadcastReturnsNotImplemented() throws Exception {
        mockMvc.perform(post("/api/v1/voice-intercom/1/broadcast")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"please leave\",\"volume\":70}"))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.status").value("UNSUPPORTED"))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("no audio was sent")));
    }

    @Test
    @DisplayName("POST broadcast 空文本仍按客户端错误返回 400")
    void broadcastEmptyTextReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/v1/voice-intercom/1/broadcast")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"\",\"volume\":70}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("FAILED"));
    }
}
