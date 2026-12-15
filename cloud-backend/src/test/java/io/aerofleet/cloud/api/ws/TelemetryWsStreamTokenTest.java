package io.aerofleet.cloud.api.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.JwtTokenProvider;
import io.aerofleet.cloud.security.StreamTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WS 握手流令牌（安全审计 F-10）：{@code ?streamToken=} 短命单次令牌取代长效 JWT 进 URL。
 * <ul>
 *   <li>有效流令牌 → 连接建立，租户域取自签发时快照（与 JWT 路径同口径）；</li>
 *   <li>同一令牌第二次使用 → 拒绝（单次用）；</li>
 *   <li>带了 streamToken 参数就只认它：坏令牌 + 有效 JWT 同现 → 拒绝（防歧义凭证）；</li>
 *   <li>未装配 StreamTokenService 时带 streamToken → 拒绝（fail-closed）；</li>
 *   <li>历史 {@code ?token=<JWT>} 仍可用（向后兼容，新前端不再使用）。</li>
 * </ul>
 */
@DisplayName("WS 握手：流令牌认证（F-10）")
class TelemetryWsStreamTokenTest {

    private JwtTokenProvider jwt;
    private DeviceRegistry registry;
    private StreamTokenService streamTokens;
    private TelemetryWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        jwt = mock(JwtTokenProvider.class);
        registry = mock(DeviceRegistry.class);
        streamTokens = new StreamTokenService();
        handler = new TelemetryWebSocketHandler(jwt, registry, false, false, 100, 100,
                new ObjectMapper(), streamTokens);
    }

    private WebSocketSession session(String id, String uri) throws Exception {
        WebSocketSession s = mock(WebSocketSession.class);
        when(s.getId()).thenReturn(id);
        when(s.isOpen()).thenReturn(true);
        when(s.getAttributes()).thenReturn(new HashMap<>());
        when(s.getHandshakeHeaders()).thenReturn(new HttpHeaders());
        when(s.getRemoteAddress()).thenReturn(new InetSocketAddress("10.10.0.1", 40000));
        when(s.getUri()).thenReturn(new URI(uri));
        return s;
    }

    @Test
    @DisplayName("有效流令牌：建立连接，租户域取自签发快照")
    void validStreamTokenIsAccepted() throws Exception {
        String token = streamTokens.issue("alice", "OPERATOR", 42);
        WebSocketSession s = session("s1", "ws://gcs.local/ws/telemetry?streamToken=" + token);

        handler.afterConnectionEstablished(s);

        verify(s, never()).close(CloseStatus.POLICY_VIOLATION);
        assertThat(s.getAttributes().get("tenantId")).isEqualTo(42);
    }

    @Test
    @DisplayName("流令牌单次用：第二次握手被拒")
    void streamTokenIsSingleUse() throws Exception {
        String token = streamTokens.issue("alice", "OPERATOR", 42);
        WebSocketSession first = session("s1", "ws://gcs.local/ws/telemetry?streamToken=" + token);
        WebSocketSession replay = session("s2", "ws://gcs.local/ws/telemetry?streamToken=" + token);

        handler.afterConnectionEstablished(first);
        handler.afterConnectionEstablished(replay);

        verify(first, never()).close(CloseStatus.POLICY_VIOLATION);
        verify(replay).close(CloseStatus.POLICY_VIOLATION);
        assertThat(replay.getAttributes()).doesNotContainKey("tenantId");
    }

    @Test
    @DisplayName("坏流令牌 + 有效 JWT 同现：只认流令牌，拒绝连接")
    void badStreamTokenDoesNotFallBackToJwt() throws Exception {
        when(jwt.validateToken(anyString())).thenReturn(true);
        when(jwt.resolveTenantScope(anyString())).thenReturn(42);
        WebSocketSession s = session("s1",
                "ws://gcs.local/ws/telemetry?streamToken=bogus&token=valid-jwt");

        handler.afterConnectionEstablished(s);

        verify(s).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    @DisplayName("未装配 StreamTokenService 时带 streamToken 被拒（fail-closed）")
    void streamTokenWithoutServiceIsRejected() throws Exception {
        TelemetryWebSocketHandler noStream = new TelemetryWebSocketHandler(
                jwt, registry, false, false, 100, 100, new ObjectMapper(), null);
        WebSocketSession s = session("s1", "ws://gcs.local/ws/telemetry?streamToken=whatever");

        noStream.afterConnectionEstablished(s);

        verify(s).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    @DisplayName("历史 ?token=<JWT> 仍可用（向后兼容）")
    void legacyQueryJwtStillAccepted() throws Exception {
        when(jwt.validateToken("legacy-jwt")).thenReturn(true);
        when(jwt.resolveTenantScope("legacy-jwt")).thenReturn(7);
        WebSocketSession s = session("s1", "ws://gcs.local/ws/telemetry?token=legacy-jwt");

        handler.afterConnectionEstablished(s);

        verify(s, never()).close(CloseStatus.POLICY_VIOLATION);
        assertThat(s.getAttributes().get("tenantId")).isEqualTo(7);
    }
}
