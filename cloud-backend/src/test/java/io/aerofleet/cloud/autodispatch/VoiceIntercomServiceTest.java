package io.aerofleet.cloud.autodispatch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link VoiceIntercomService} 单元测试（当前 fail-closed）。
 * <p>
 * 当前没有真实音频下行通道：启停、广播必须返回 UNSUPPORTED，
 * 不得伪造 ACTIVE/SENT 状态或写入“已发送”广播历史；输入校验仍保留。
 */
@DisplayName("VoiceIntercomService 语音对讲服务（当前 fail-closed）")
class VoiceIntercomServiceTest {

    private VoiceIntercomService service;

    @BeforeEach
    void setUp() {
        service = new VoiceIntercomService();
    }

    @Test
    @DisplayName("startIntercom 明确返回 UNSUPPORTED，不伪造成 ACTIVE")
    void startIntercomIsUnsupported() {
        VoiceIntercomService.IntercomState state = service.startIntercom(1);

        assertThat(state.getStatus()).isEqualTo(VoiceIntercomService.IntercomStatus.UNSUPPORTED);
        assertThat(state.getStartTimeMs()).isZero();
        assertThat(service.activeCount()).isZero();
    }

    @Test
    @DisplayName("stopIntercom 明确返回 UNSUPPORTED，不伪造停止时间")
    void stopIntercomIsUnsupported() {
        service.startIntercom(1);
        VoiceIntercomService.IntercomState state = service.stopIntercom(1);

        assertThat(state.getStatus()).isEqualTo(VoiceIntercomService.IntercomStatus.UNSUPPORTED);
        assertThat(state.getStopTimeMs()).isZero();
    }

    @Test
    @DisplayName("getStatus 对未操作过的无人机也返回 UNSUPPORTED")
    void getStatusIsUnsupported() {
        VoiceIntercomService.IntercomState state = service.getStatus(1);

        assertThat(state.getStatus()).isEqualTo(VoiceIntercomService.IntercomStatus.UNSUPPORTED);
    }

    @Test
    @DisplayName("broadcast 返回 UNSUPPORTED 并明确未发送，不写入广播历史")
    void broadcastIsUnsupportedAndDoesNotRecordHistory() {
        VoiceIntercomService.BroadcastResult result = service.broadcast(1, "请立即离开", 70);

        assertThat(result.getStatus()).isEqualTo("UNSUPPORTED");
        assertThat(result.getMessage()).contains("not implemented");
        assertThat(result.getMessage()).contains("no audio was sent");
        assertThat(result.getVolume()).isEqualTo(70);
        List<VoiceIntercomService.BroadcastRecord> history = service.getBroadcastHistory(1, 10);
        assertThat(history).isEmpty();
    }

    @Test
    @DisplayName("broadcast 文本为空时仍返回 FAILED")
    void broadcastEmptyTextReturnsFailed() {
        VoiceIntercomService.BroadcastResult result = service.broadcast(1, "", 70);

        assertThat(result.getStatus()).isEqualTo("FAILED");
        assertThat(result.getMessage()).contains("empty");
    }

    @Test
    @DisplayName("broadcast 文本为 null 时仍返回 FAILED")
    void broadcastNullTextReturnsFailed() {
        VoiceIntercomService.BroadcastResult result = service.broadcast(1, null, 70);

        assertThat(result.getStatus()).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("broadcast 文本超长时仍返回 FAILED")
    void broadcastTooLongTextReturnsFailed() {
        String longText = "a".repeat(VoiceIntercomService.MAX_TEXT_LENGTH + 1);
        VoiceIntercomService.BroadcastResult result = service.broadcast(1, longText, 70);

        assertThat(result.getStatus()).isEqualTo("FAILED");
        assertThat(result.getMessage()).contains("exceeds");
    }

    @Test
    @DisplayName("broadcast 仍规范化音量，但状态仍是 UNSUPPORTED")
    void broadcastNormalizesVolumeButRemainsUnsupported() {
        VoiceIntercomService.BroadcastResult defaulted = service.broadcast(1, "test", 0);
        VoiceIntercomService.BroadcastResult capped = service.broadcast(1, "test", 200);

        assertThat(defaulted.getVolume()).isEqualTo(VoiceIntercomService.DEFAULT_VOLUME);
        assertThat(capped.getVolume()).isEqualTo(VoiceIntercomService.MAX_VOLUME);
        assertThat(defaulted.getStatus()).isEqualTo("UNSUPPORTED");
        assertThat(capped.getStatus()).isEqualTo("UNSUPPORTED");
    }

    @Test
    @DisplayName("反复启停后仍无活跃对讲，广播历史保持为空")
    void repeatedOperationsNeverCreateActiveOrHistoryState() {
        service.startIntercom(1);
        service.stopIntercom(1);
        service.startIntercom(1);
        service.broadcast(1, "test", 70);

        assertThat(service.activeCount()).isZero();
        assertThat(service.getBroadcastHistory(0, 0)).isEmpty();
    }
}
