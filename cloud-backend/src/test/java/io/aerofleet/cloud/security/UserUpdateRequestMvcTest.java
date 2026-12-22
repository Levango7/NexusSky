package io.aerofleet.cloud.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code PUT /api/v1/users/{id}} 在 HTTP 层的 Bean Validation 行为。
 * <p>
 * 为什么必须单独有一个走 MockMvc 的类：{@code UserControllerTest} 直接实例化 Controller，
 * 完全绕过 {@code @Valid @RequestBody}。修复前 PUT 复用创建 DTO（username/password/role 均
 * {@code @NotBlank}），直调单测全部绿灯，而 HTTP 上任何局部更新都被 400
 * （username is required）——前端 {@code api.updateUser} 发送的
 * {@code {role, enabled, tenantId, password?}} 不带 username，用户编辑功能实际不可用。
 * <p>
 * 本类用 {@code MockMvcBuilders.standaloneSetup}：不需要 Spring 上下文/数据库，但走完整的
 * JSON 反序列化 + JSR-303 校验 + 状态码映射。
 */
@DisplayName("PUT /api/v1/users/{id} 局部更新 HTTP 层校验")
class UserUpdateRequestMvcTest {

    private UserRepository userRepository;
    private PasswordEncoder passwordEncoder;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        passwordEncoder = mock(PasswordEncoder.class);
        JwtDecoder jwtDecoder = mock(JwtDecoder.class);
        mvc = MockMvcBuilders.standaloneSetup(
                new UserController(userRepository, passwordEncoder, jwtDecoder)).build();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private void stubSave() {
        when(userRepository.save(any(UserEntity.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    @DisplayName("前端实际 payload（无 username、无 password）被接受：{role, enabled, tenantId}")
    void frontendPayloadWithoutUsernameOrPassword_isAccepted() throws Exception {
        UserEntity existing = new UserEntity(1, "user1", "oldHash", "ADMIN", 1, true, Instant.now());
        when(userRepository.findById(1)).thenReturn(Optional.of(existing));
        stubSave();

        mvc.perform(put("/api/v1/users/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"OPERATOR\",\"enabled\":false,\"tenantId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("OPERATOR"))
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.username").value("user1"));
    }

    @Test
    @DisplayName("只传 enabled 也能更新（修复前被 username/password/role 的 @NotBlank 拦成 400）")
    void enabledOnly_isAccepted() throws Exception {
        UserEntity existing = new UserEntity(1, "user1", "oldHash", "ADMIN", 1, true, Instant.now());
        when(userRepository.findById(1)).thenReturn(Optional.of(existing));
        stubSave();

        mvc.perform(put("/api/v1/users/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.role").value("ADMIN"));
    }

    @Test
    @DisplayName("只改 role 时省略的 enabled 保持原值：已禁用账号不被重新启用")
    void roleOnlyOnDisabledUser_keepsDisabled() throws Exception {
        UserEntity existing = new UserEntity(1, "user1", "oldHash", "OPERATOR", 1, false, Instant.now());
        when(userRepository.findById(1)).thenReturn(Optional.of(existing));
        stubSave();

        mvc.perform(put("/api/v1/users/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"OBSERVER\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("OBSERVER"))
                .andExpect(jsonPath("$.enabled").value(false));
    }

    @Test
    @DisplayName("只传 password 也能更新哈希（无 username / role 不 400）")
    void passwordOnly_updatesHash() throws Exception {
        UserEntity existing = new UserEntity(1, "user1", "oldHash", "ADMIN", 1, true, Instant.now());
        when(userRepository.findById(1)).thenReturn(Optional.of(existing));
        when(passwordEncoder.encode("newPassword")).thenReturn("newEncodedHash");
        stubSave();

        mvc.perform(put("/api/v1/users/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"newPassword\"}"))
                .andExpect(status().isOk());

        ArgumentCaptor<UserEntity> captor = ArgumentCaptor.forClass(UserEntity.class);
        verify(userRepository).save(captor.capture());
        assertThat(captor.getValue().getPasswordHash()).isEqualTo("newEncodedHash");
    }

    @Test
    @DisplayName("请求体里的 username 被忽略：不允许借 PUT 改名")
    void usernameInBody_isIgnored() throws Exception {
        UserEntity existing = new UserEntity(1, "user1", "oldHash", "ADMIN", 1, true, Instant.now());
        when(userRepository.findById(1)).thenReturn(Optional.of(existing));
        stubSave();

        mvc.perform(put("/api/v1/users/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"hacker\",\"role\":\"OBSERVER\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("user1"))
                .andExpect(jsonPath("$.role").value("OBSERVER"));
    }

    @Test
    @DisplayName("空对象 {} 是合法的 no-op：200 且所有字段保持原值")
    void emptyBody_isNoOp() throws Exception {
        UserEntity existing = new UserEntity(1, "user1", "oldHash", "ADMIN", 1, true, Instant.now());
        when(userRepository.findById(1)).thenReturn(Optional.of(existing));
        stubSave();

        mvc.perform(put("/api/v1/users/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("user1"))
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andExpect(jsonPath("$.enabled").value(true));
        verify(passwordEncoder, never()).encode(any());
    }

    @Test
    @DisplayName("非法 role 仍返回 400（Controller 自身枚举校验未被放松）")
    void invalidRole_stillReturns400() throws Exception {
        UserEntity existing = new UserEntity(1, "user1", "oldHash", "ADMIN", 1, true, Instant.now());
        when(userRepository.findById(1)).thenReturn(Optional.of(existing));

        mvc.perform(put("/api/v1/users/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"SUPERUSER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid role, must be one of: ADMIN, OPERATOR, OBSERVER"));
    }

    @Test
    @DisplayName("创建接口 POST /users 仍要求 username/password/role 必填（校验未被放松）")
    void createEndpoint_stillRequiresCreateFields() throws Exception {
        mvc.perform(post("/api/v1/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"OPERATOR\"}"))
                .andExpect(status().isBadRequest());
    }
}
