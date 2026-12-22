package io.aerofleet.cloud.autodispatch;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;

/**
 * 语音对讲 REST API（P0-1 安防报警→无人机自动出警闭环）。
 * <p>
 * 端点前缀 {@code /api/v1/voice-intercom}，覆盖：
 * <ul>
 *   <li>启动双向语音对讲（{@code POST /{sysid}/start}）</li>
 *   <li>停止语音对讲（{@code POST /{sysid}/stop}）</li>
 *   <li>语音对讲状态查询（{@code GET /{sysid}/status}）</li>
 *   <li>广播喊话（{@code POST /{sysid}/broadcast}）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/voice-intercom")
@Tag(name = "VoiceIntercom", description = "语音对讲 REST API：双向对讲启停、状态查询、广播喊话")
@RequireRole(Role.OBSERVER)
public class VoiceIntercomController {

    private static final Logger log = LoggerFactory.getLogger(VoiceIntercomController.class);

    private final VoiceIntercomService service;

    public VoiceIntercomController(VoiceIntercomService service) {
        this.service = service;
    }

    /**
     * 启动双向语音对讲。
     *
     * @param sysid 无人机 systemId
     * @return 启动后的对讲状态
     */
    @Operation(summary = "启动双向语音对讲")
    @ApiResponses({
            @ApiResponse(responseCode = "501", description = "当前未实现真实音频下行，明确不支持"),
            @ApiResponse(responseCode = "404", description = "无人机未注册")
    })
    @PostMapping("/{sysid}/start")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> start(@PathVariable("sysid") int sysid) {
        VoiceIntercomService.IntercomState state = service.startIntercom(sysid);
        log.info("intercom start requested: sysid={} status={}", sysid, state.getStatus());
        return intercomStateResponse(state);
    }

    /**
     * 停止语音对讲。
     *
     * @param sysid 无人机 systemId
     * @return 停止后的对讲状态
     */
    @Operation(summary = "停止语音对讲")
    @ApiResponse(responseCode = "501", description = "当前未实现真实音频下行，明确不支持")
    @PostMapping("/{sysid}/stop")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> stop(@PathVariable("sysid") int sysid) {
        VoiceIntercomService.IntercomState state = service.stopIntercom(sysid);
        log.info("intercom stop requested: sysid={} status={}", sysid, state.getStatus());
        return intercomStateResponse(state);
    }

    /**
     * 语音对讲状态查询。
     *
     * @param sysid 无人机 systemId
     * @return 对讲状态
     */
    @Operation(summary = "语音对讲状态查询")
    @ApiResponse(responseCode = "200", description = "对讲状态")
    @GetMapping("/{sysid}/status")
    public ResponseEntity<Map<String, Object>> status(@PathVariable("sysid") int sysid) {
        VoiceIntercomService.IntercomState state = service.getStatus(sysid);
        return ResponseEntity.ok(intercomStateToMap(state));
    }

    /**
     * 广播喊话：将文本转为语音指令发送给无人机。
     * <p>
     * body: {@code {"text": "请立即离开", "volume": 70}}
     *
     * @param sysid 无人机 systemId
     * @param body  广播请求体
     * @return 广播结果
     */
    @Operation(summary = "广播喊话", description = "body: {text, volume}")
    @ApiResponses({
            @ApiResponse(responseCode = "501", description = "当前未实现真实音频下行，明确不支持"),
            @ApiResponse(responseCode = "400", description = "文本为空或过长")
    })
    @PostMapping("/{sysid}/broadcast")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> broadcast(@PathVariable("sysid") int sysid,
                                                         @Valid @RequestBody VoiceIntercomRequests.Broadcast req) {
        String text = req.text();
        int volume = req.volume() == null ? 0 : req.volume();

        VoiceIntercomService.BroadcastResult result = service.broadcast(sysid, text, volume);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("sysid", result.getSysid());
        resp.put("status", result.getStatus());
        resp.put("message", result.getMessage());
        resp.put("volume", result.getVolume());
        resp.put("timestamp", System.currentTimeMillis());
        HttpStatus code = switch (result.getStatus()) {
            case "FAILED" -> HttpStatus.BAD_REQUEST;
            case "UNSUPPORTED" -> HttpStatus.NOT_IMPLEMENTED;
            default -> HttpStatus.OK;
        };
        return ResponseEntity.status(code).body(resp);
    }

    private static ResponseEntity<Map<String, Object>> intercomStateResponse(
            VoiceIntercomService.IntercomState state) {
        Map<String, Object> body = intercomStateToMap(state);
        HttpStatus status = state.getStatus() == VoiceIntercomService.IntercomStatus.UNSUPPORTED
                ? HttpStatus.NOT_IMPLEMENTED : HttpStatus.OK;
        return ResponseEntity.status(status).body(body);
    }

    private static Map<String, Object> intercomStateToMap(VoiceIntercomService.IntercomState s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sysid", s.getSysid());
        m.put("status", s.getStatus().name());
        m.put("startTimeMs", s.getStartTimeMs());
        m.put("stopTimeMs", s.getStopTimeMs());
        if (s.getStatus() == VoiceIntercomService.IntercomStatus.UNSUPPORTED) {
            m.put("message", "voice intercom downlink is not implemented");
        }
        return m;
    }
}
