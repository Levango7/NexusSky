package io.aerofleet.cloud.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AuthController 认证端点单测（直接实例化，无 Spring 上下文 / MockMvc）。
 * <p>
 * 验证登录、令牌刷新的状态码与响应体，使用 MockHttpServletRequest 提供 request 信息。
 */
@DisplayName("AuthController 认证端点 (登录 / 刷新)")
class AuthControllerTest {

    private static final String SECRET = "this-is-a-test-secret-key-32bytes!";
    private static final String USERS_CONFIG = "admin:admin,operator:op123";
    private static final long EXPIRY_SECONDS = 3600L;

    private JwtTokenProvider tokenProvider;
    private PasswordEncoder passwordEncoder;
    private StreamTokenService streamTokenService;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        tokenProvider = new JwtTokenProvider(SECRET);
        passwordEncoder = new BCryptPasswordEncoder();
        streamTokenService = new StreamTokenService();
        controller = new AuthController(tokenProvider, passwordEncoder, USERS_CONFIG,
                EXPIRY_SECONDS, streamTokenService, null);
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        ApiKeyContext.clear();
        TenantContext.clear();
    }

    /** 构造一个带 remoteAddr 的 MockHttpServletRequest。 */
    private static MockHttpServletRequest request() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        return req;
    }

    private static Map<String, String> body(String username, String password) {
        Map<String, String> b = new HashMap<>();
        if (username != null) b.put("username", username);
        if (password != null) b.put("password", password);
        return b;
    }

    // ===== /login =====

    @Test
    @DisplayName("login 正确凭据返回 200 + token + username")
    void login_success_returnsToken() {
        ResponseEntity<Map<String, Object>> resp =
                controller.login(body("admin", "admin"), request());

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("token")).isNotNull();
        assertThat(body.get("token").toString()).isNotBlank();
        assertThat(body.get("expiresIn")).isEqualTo(EXPIRY_SECONDS);
        assertThat(body.get("username")).isEqualTo("admin");
        assertThat(body.get("role")).isEqualTo("OPERATOR");
        assertThat(body).containsKey("tenantId");
        assertThat(body.get("tenantId")).isNull();
    }

    @Test
    @DisplayName("login 错误密码返回 401 invalid credentials")
    void login_wrongPassword_returns401() {
        ResponseEntity<Map<String, Object>> resp =
                controller.login(body("admin", "wrong"), request());

        assertThat(resp.getStatusCode().value()).isEqualTo(401);
        assertThat(resp.getBody().get("error")).isEqualTo("invalid credentials");
    }

    @Test
    @DisplayName("login 不存在的用户返回 401 invalid credentials")
    void login_unknownUser_returns401() {
        ResponseEntity<Map<String, Object>> resp =
                controller.login(body("nobody", "whatever"), request());

        assertThat(resp.getStatusCode().value()).isEqualTo(401);
        assertThat(resp.getBody().get("error")).isEqualTo("invalid credentials");
    }

    @Test
    @DisplayName("login 缺 username/password 字段返回 400")
    void login_missingFields_returns400() {
        // 缺 password
        ResponseEntity<Map<String, Object>> resp1 =
                controller.login(body("admin", null), request());
        assertThat(resp1.getStatusCode().value()).isEqualTo(400);
        assertThat(resp1.getBody().get("error").toString()).contains("required");

        // 缺 username
        ResponseEntity<Map<String, Object>> resp2 =
                controller.login(body(null, "admin"), request());
        assertThat(resp2.getStatusCode().value()).isEqualTo(400);

        // 两者都缺
        ResponseEntity<Map<String, Object>> resp3 =
                controller.login(new HashMap<>(), request());
        assertThat(resp3.getStatusCode().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("login 第二个用户 operator 正确凭据也能登录成功")
    void login_secondUser_success() {
        ResponseEntity<Map<String, Object>> resp =
                controller.login(body("operator", "op123"), request());

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("username")).isEqualTo("operator");
        assertThat(resp.getBody().get("role")).isEqualTo("OPERATOR");
        assertThat(resp.getBody().get("token")).isNotNull();
        assertThat(resp.getBody().get("role")).isEqualTo("OPERATOR");
    }

    // ===== /refresh =====

    @Test
    @DisplayName("refresh 有效 Bearer token 返回 200 + 新 token")
    void refresh_validToken_returnsNewToken() {
        String token = tokenProvider.generateToken("admin", Duration.ofSeconds(EXPIRY_SECONDS));
        ResponseEntity<Map<String, Object>> resp = controller.refresh("Bearer " + token);

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("token")).isNotNull();
        assertThat(body.get("token").toString()).isNotBlank();
        assertThat(body.get("expiresIn")).isEqualTo(EXPIRY_SECONDS);
        assertThat(body.get("role")).isEqualTo("OPERATOR");
        assertThat(body).containsKey("tenantId");
        assertThat(body.get("tenantId")).isNull();
        // 新令牌应可验证
        assertThat(tokenProvider.validateToken(body.get("token").toString())).isTrue();
    }

    @Test
    @DisplayName("refresh 缺少 Authorization header 返回 401")
    void refresh_missingHeader_returns401() {
        ResponseEntity<Map<String, Object>> resp = controller.refresh(null);
        assertThat(resp.getStatusCode().value()).isEqualTo(401);
        assertThat(resp.getBody().get("error")).isNotNull();
    }

    @Test
    @DisplayName("refresh 无效 token 返回 401")
    void refresh_invalidToken_returns401() {
        ResponseEntity<Map<String, Object>> resp = controller.refresh("Bearer invalid.token.value");
        assertThat(resp.getStatusCode().value()).isEqualTo(401);
        assertThat(resp.getBody().get("error")).isNotNull();
    }

    @Test
    @DisplayName("refresh 非 Bearer 前缀的 header 返回 401")
    void refresh_nonBearerHeader_returns401() {
        ResponseEntity<Map<String, Object>> resp = controller.refresh("Basic sometoken");
        assertThat(resp.getStatusCode().value()).isEqualTo(401);
    }

    // ===== 内存用户角色（P0-2：RBAC 可用的前提）=====

    @Test
    @DisplayName("内存用户缺省角色 OPERATOR 并写入 token 的 role claim")
    void login_memoryUserDefaultsToOperator() {
        ResponseEntity<Map<String, Object>> resp = controller.login(body("operator", "op123"), request());
        assertThat(resp.getStatusCode().value()).isEqualTo(200);

        Jwt jwt = tokenProvider.getDecoder().decode(resp.getBody().get("token").toString());
        assertThat(jwt.getClaimAsString("role")).isEqualTo("OPERATOR");
        assertThat(resp.getBody().get("role")).isEqualTo("OPERATOR");
    }

    @Test
    @DisplayName("users 配置第三段可显式指定 ADMIN 角色")
    void login_explicitRoleFromConfig() {
        AuthController rootController = new AuthController(tokenProvider, passwordEncoder,
                "root:rootpw:ADMIN", EXPIRY_SECONDS, new StreamTokenService(), null);

        ResponseEntity<Map<String, Object>> resp = rootController.login(body("root", "rootpw"), request());
        assertThat(resp.getStatusCode().value()).isEqualTo(200);

        Jwt jwt = tokenProvider.getDecoder().decode(resp.getBody().get("token").toString());
        assertThat(jwt.getClaimAsString("role")).isEqualTo("ADMIN");
        assertThat(resp.getBody().get("role")).isEqualTo("ADMIN");
    }

    @Test
    @DisplayName("口令含冒号且末段不是角色名时整段仍视为口令（不被当角色）")
    void login_passwordWithColonIsNotMistakenForRole() {
        AuthController colonController = new AuthController(tokenProvider, passwordEncoder,
                "svc:a:b", EXPIRY_SECONDS, new StreamTokenService(), null);

        assertThat(colonController.login(body("svc", "a:b"), request()).getStatusCode().value()).isEqualTo(200);
        assertThat(colonController.login(body("svc", "a"), request()).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("refresh 时用户已不在内存配置中返回 401（与 DB 模式行为一致）")
    void refresh_removedMemoryUser_returns401() {
        AuthController soloController = new AuthController(tokenProvider, passwordEncoder,
                "solo:solo:ADMIN", EXPIRY_SECONDS, new StreamTokenService(), null);
        String token = soloController.login(body("solo", "solo"), request())
                .getBody().get("token").toString();
        assertThat(soloController.refresh("Bearer " + token).getStatusCode().value()).isEqualTo(200);

        AuthController withoutSolo = new AuthController(tokenProvider, passwordEncoder,
                "other:other", EXPIRY_SECONDS, new StreamTokenService(), null);
        assertThat(withoutSolo.refresh("Bearer " + token).getStatusCode().value()).isEqualTo(401);
    }

    // ===== /stream-token（SSE 流令牌签发）=====

    @Test
    @DisplayName("stream-token：JWT 凭证签发 200 + token + expiresIn=60，消费后绑定签发角色")
    void streamToken_jwtCredential_issuesToken() {
        String jwt = controller.login(body("admin", "admin"), request())
                .getBody().get("token").toString();
        MockHttpServletRequest req = request();
        req.addHeader("Authorization", "Bearer " + jwt);

        ResponseEntity<Map<String, Object>> resp = controller.issueStreamToken(req);

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> respBody = resp.getBody();
        assertThat(respBody).isNotNull();
        assertThat(respBody.get("token").toString()).isNotBlank();
        assertThat(respBody.get("expiresIn")).isEqualTo(60L);
        // 同一 service 实例消费：令牌绑定签发时的角色（users 配置默认 OPERATOR）
        StreamTokenService.Grant grant =
                streamTokenService.consume(respBody.get("token").toString());
        assertThat(grant).isNotNull();
        assertThat(grant.role()).isEqualTo("OPERATOR");
    }

    @Test
    @DisplayName("stream-token：无任何可解析角色 → 403（fail-closed）")
    void streamToken_noRole_returns403() {
        ResponseEntity<Map<String, Object>> resp = controller.issueStreamToken(request());

        assertThat(resp.getStatusCode().value()).isEqualTo(403);
        assertThat(resp.getBody().get("error")).isNotNull();
    }

    @Test
    @DisplayName("stream-token：API Key 角色源同样可签发（无 JWT 头时降级 ApiKeyContext）")
    void streamToken_apiKeyRole_issuesToken() {
        ApiKeyContext.set("key-ci-1", 7, "[\"telemetry:write\"]", "OBSERVER", null);
        try {
            ResponseEntity<Map<String, Object>> resp = controller.issueStreamToken(request());

            assertThat(resp.getStatusCode().value()).isEqualTo(200);
            StreamTokenService.Grant grant =
                    streamTokenService.consume(resp.getBody().get("token").toString());
            assertThat(grant).isNotNull();
            assertThat(grant.role()).isEqualTo("OBSERVER");
            assertThat(grant.tenantScope()).isEqualTo(7);
        } finally {
            ApiKeyContext.clear();
        }
    }

    @Test
    @DisplayName("stream-token：签发的令牌单次用，第二次消费为 null")
    void streamToken_issuedTokenIsSingleUse() {
        String jwt = controller.login(body("admin", "admin"), request())
                .getBody().get("token").toString();
        MockHttpServletRequest req = request();
        req.addHeader("Authorization", "Bearer " + jwt);
        String token = controller.issueStreamToken(req).getBody().get("token").toString();

        assertThat(streamTokenService.consume(token)).isNotNull();
        assertThat(streamTokenService.consume(token)).isNull();
    }

    // ===== 变异收口（P1 #7）：无认证主体的容量记账哨兵 + parseUsers 两个边界 =====

    @Test
    @DisplayName("stream-token：无认证主体时 subject 落哨兵 \"unknown\"（离开它容量记账把无主体混成空串）")
    void streamTokenSubjectIsUnknownWithoutAuthContext() {
        StreamTokenService service = mock(StreamTokenService.class);
        when(service.issue(anyString(), anyString(), any())).thenReturn("tok-1");
        AuthController controller = new AuthController(tokenProvider, passwordEncoder, USERS_CONFIG,
                EXPIRY_SECONDS, service, null);
        // API Key 上下文提供角色（流令牌鉴权源之一），但 SecurityContext 无认证主体。
        ApiKeyContext.set("nsk_1_aaaa", 7, "[ingest]", "OPERATOR", null);

        ResponseEntity<Map<String, Object>> resp = controller.issueStreamToken(request());

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        ArgumentCaptor<String> subjects = ArgumentCaptor.forClass(String.class);
        verify(service).issue(subjects.capture(), org.mockito.ArgumentMatchers.eq("OPERATOR"), any());
        // 变异收口：哨兵返回 ""（EmptyObjectReturnVals）时，"无主体"与空 subject 混淆，
        // 容量记账里它和真实空用户名账号落进同一桶。
        assertThat(subjects.getValue()).isEqualTo("unknown");
    }

    @Test
    @DisplayName("users 配置：缺用户名的条目（\":pass\"）被忽略，空用户名不可登录")
    void parseUsersIgnoresEntryWithoutUsername() {
        // 含一个合法条目，避开构造器"users 空且无 repo"的 fail-fast
        AuthController controller = new AuthController(tokenProvider, passwordEncoder, ":pass,admin:admin",
                EXPIRY_SECONDS, streamTokenService, null);

        // first <= 0 拒绝 first==0（冒号在开头 = 空用户名）；
        // < 0 边界变异会放进 username="" 的账号，且它能登录。
        assertThat(controller.login(body("", "pass"), request()).getStatusCode().value())
                .as("空用户名条目必须被忽略").isEqualTo(401);
    }

    @Test
    @DisplayName("users 配置：\"u1::ADMIN\" 不解析出空口令+ADMIN（rest 以冒号开头时角色段不成立）")
    void parseUsersDoesNotTreatLeadingColonAsRole() {
        AuthController controller = new AuthController(tokenProvider, passwordEncoder, "u1::ADMIN,admin:admin",
                EXPIRY_SECONDS, streamTokenService, null);

        assertThat(controller.login(body("u1", ""), request()).getStatusCode().value())
                .as("空口令不许通过：last>0 → >=0 变异会把 \"::ADMIN\" 解析成 空口令+ADMIN 角色（弱口令出厂）")
                .isEqualTo(401);
        // 反向对照：真实口令（含冒号）能登——证明边界没有误伤合法形状
        assertThat(controller.login(body("u1", ":ADMIN"), request()).getStatusCode().value())
                .isEqualTo(200);
    }
}
