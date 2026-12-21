package io.aerofleet.cloud.security;

import io.aerofleet.cloud.api.controller.VisionController;
import io.aerofleet.cloud.audit.AuditInterceptor;
import io.aerofleet.cloud.autodispatch.VideoStreamController;
import io.aerofleet.cloud.autodispatch.VideoStreamService;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.vision.CaptureService;
import io.aerofleet.cloud.vision.OrbitJobManager;
import io.aerofleet.cloud.vision.OrbitService;
import io.aerofleet.cloud.vision.TargetTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 路径带 {@code {sysid}} 的端点的租户可见性守卫（安全审查，2026-12-21）。
 *
 * <h2>被钉住的缺陷</h2>
 * 可见性判断此前只在 {@code DroneController.require()} 与个别控制器里有。按
 * {@code @PathVariable("sysid")} 扫全仓，另有 11 个控制器共 25 个端点直接拿 sysid 调下游
 * 服务：任何租户的操作员枚举 1~255 就能对别租户的无人机启停视频流、语音广播、下环绕飞行任务。
 *
 * <h2>本类证明的不变式</h2>
 * <ul>
 *   <li>已登记但不可见的设备 ⇒ 404「unknown or not visible」，控制器与下游服务不被触达；</li>
 *   <li>本租户设备、全局域、基础设施/未登记 sysid、不带 sysid 的路径 ⇒ 照常放行
 *       （守卫不得把正常路径一起拦掉）；</li>
 *   <li>守卫经 {@link SecurityInterceptorConfig} 注册进真实 MVC 拦截器链，对真实控制器生效。</li>
 * </ul>
 */
@DisplayName("SysidVisibilityInterceptor：{sysid} 路径端点的租户可见性")
class SysidVisibilityInterceptorTest {

    private static final int TENANT_A = 7;
    private static final int TENANT_B = 8;
    private static final int DRONE_A = 1;    // 租户 A 的无人机
    private static final int DRONE_B = 2;    // 租户 B 的无人机
    private static final int UNOWNED = 3;    // 已登记、未归属任何租户的设备
    private static final int DRONE_A2 = 4;   // 租户 A 的另一架（验证设备 Key 绑定需要同租户两架）
    private static final int INFRA = 200;    // 基站/中继等基础设施：不在 DeviceRegistry 登记

    private static DeviceRegistry newRegistry() {
        DeviceRegistry registry = new DeviceRegistry();
        registry.registerIfAbsent(DRONE_A).tenantId = TENANT_A;
        registry.registerIfAbsent(DRONE_B).tenantId = TENANT_B;
        registry.registerIfAbsent(UNOWNED).tenantId = null;
        registry.registerIfAbsent(DRONE_A2).tenantId = TENANT_A;
        return registry;
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
        ApiKeyContext.clear();
    }

    // ------------------------------------------------------------------
    // 单元：守卫规则本身
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("规则")
    class Rules {

        private SysidVisibilityInterceptor interceptor;
        private MockHttpServletResponse response;

        @SuppressWarnings("unused")
        private static class Probe {
            public void handle() { }
        }

        private final HandlerMethod handler =
                new HandlerMethod(new Probe(), Probe.class.getDeclaredMethods()[0]);

        @BeforeEach
        void setUp() {
            interceptor = new SysidVisibilityInterceptor(newRegistry());
            response = new MockHttpServletResponse();
        }

        private boolean preHandle(Object sysid) throws Exception {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/probe/" + sysid);
            request.setRequestURI("/api/v1/probe/" + sysid);
            if (sysid != null) {
                request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("sysid", sysid));
            }
            return interceptor.preHandle(request, response, handler);
        }

        @Test
        @DisplayName("他租户的无人机 ⇒ 404 unknown or not visible")
        void otherTenantDroneIsRejected() throws Exception {
            TenantContext.setTenantId(TENANT_B);
            assertThat(preHandle(String.valueOf(DRONE_A))).isFalse();
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(response.getContentAsString())
                    .isEqualTo("{\"error\":\"sysid " + DRONE_A + " unknown or not visible\"}");
        }

        @Test
        @DisplayName("本租户的无人机 ⇒ 放行")
        void ownTenantDronePasses() throws Exception {
            TenantContext.setTenantId(TENANT_A);
            assertThat(preHandle(String.valueOf(DRONE_A))).isTrue();
            assertThat(response.getStatus()).isEqualTo(200);
        }

        @Test
        @DisplayName("未归属设备：租户会话不可见（映射缺失不是授权），全局域可见")
        void unownedDeviceInvisibleToTenantSessions() throws Exception {
            TenantContext.setTenantId(TENANT_A);
            assertThat(preHandle(String.valueOf(UNOWNED))).isFalse();

            TenantContext.clear();
            assertThat(preHandle(String.valueOf(UNOWNED))).isTrue();
        }

        @Test
        @DisplayName("NO_ACCESS 哨兵：任何已登记设备都不可见")
        void noAccessSeesNothing() throws Exception {
            TenantContext.setTenantId(TenantContext.NO_ACCESS);
            assertThat(preHandle(String.valueOf(DRONE_A))).isFalse();
            assertThat(preHandle(String.valueOf(UNOWNED))).isFalse();
        }

        @Test
        @DisplayName("全局域（无租户上下文）：全部可见——单租户私有化部署不受影响")
        void globalScopeSeesEverything() throws Exception {
            assertThat(preHandle(String.valueOf(DRONE_A))).isTrue();
            assertThat(preHandle(String.valueOf(DRONE_B))).isTrue();
            assertThat(preHandle(String.valueOf(UNOWNED))).isTrue();
        }

        @Test
        @DisplayName("API Key 的租户域优先于 JWT 租户域")
        void apiKeyTenantTakesPrecedence() throws Exception {
            TenantContext.setTenantId(TENANT_A);
            ApiKeyContext.set("key-1", TENANT_B, null, null);
            assertThat(preHandle(String.valueOf(DRONE_A)))
                    .as("API Key 落在租户 B 时不得看到租户 A 的设备")
                    .isFalse();
        }

        @Test
        @DisplayName("基础设施 / 未登记的 sysid ⇒ 放行，交控制器按原语义处理")
        void unregisteredSysidPassesThrough() throws Exception {
            TenantContext.setTenantId(TENANT_B);
            assertThat(preHandle(String.valueOf(INFRA))).isTrue();
            assertThat(preHandle("999")).isTrue();
        }

        @Test
        @DisplayName("路径不带 sysid 变量 / 非控制器 handler ⇒ 不介入")
        void ignoresIrrelevantRequests() throws Exception {
            TenantContext.setTenantId(TENANT_B);
            assertThat(preHandle(null)).isTrue();

            MockHttpServletRequest bare = new MockHttpServletRequest("GET", "/api/v1/drones");
            assertThat(interceptor.preHandle(bare, response, new Object())).isTrue();
        }

        @Test
        @DisplayName("sysid 解析不出来 ⇒ 拒绝（fail-closed），且不回显客户端控制的原始值")
        void unparseableSysidIsRejected() throws Exception {
            assertThat(preHandle("not-a-number")).isFalse();
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(response.getContentType())
                    .as("拒绝响应必须是 JSON（客户端按 JSON 解析错误体）")
                    .startsWith("application/json");
            assertThat(response.getContentAsString())
                    .as("原始值由客户端控制，不得进响应体")
                    .isEqualTo("{\"error\":\"sysid unknown or not visible\"}").doesNotContain("not-a-number");

            response = new MockHttpServletResponse();
            assertThat(preHandle("")).isFalse();
            assertThat(response.getStatus()).isEqualTo(404);
        }

        @Test
        @DisplayName("解析与控制器绑定同源：0x 前缀 / 正负号 / 内部空白都按 Spring 的规则取值")
        void parsingFollowsSpringBindingRules() {
            assertThat(SysidVisibilityInterceptor.parseSysid("0x1")).isEqualTo(1);
            assertThat(SysidVisibilityInterceptor.parseSysid("0X02")).isEqualTo(2);
            assertThat(SysidVisibilityInterceptor.parseSysid("+1")).isEqualTo(1);
            assertThat(SysidVisibilityInterceptor.parseSysid("1 2")).as("Spring 绑定会忽略内部空白").isEqualTo(12);
            assertThat(SysidVisibilityInterceptor.parseSysid(" 3 ")).isEqualTo(3);
            assertThat(SysidVisibilityInterceptor.parseSysid("1.0")).isNull();
            assertThat(SysidVisibilityInterceptor.parseSysid("99999999999")).as("溢出 int 同样绑不上").isNull();
            // 已是数字原样取 int；null 原样回 null；toString 自己抛异常也按「解析不出」处理
            assertThat(SysidVisibilityInterceptor.parseSysid(7)).isEqualTo(7);
            assertThat(SysidVisibilityInterceptor.parseSysid(null)).isNull();
            assertThat(SysidVisibilityInterceptor.parseSysid(new Object() {
                @Override
                public String toString() {
                    throw new IllegalStateException("boom");
                }
            })).isNull();
        }

        @Test
        @DisplayName("拒绝日志带租户上下文标签：NO_ACCESS 不打哨兵数字，租户 ID 原样打出")
        void rejectionLogNamesTenantScope() throws Exception {
            TenantContext.setTenantId(TenantContext.NO_ACCESS);
            try (LogWiretap logs = LogWiretap.on(SysidVisibilityInterceptor.class)) {
                assertThat(preHandle(String.valueOf(DRONE_A))).isFalse();
                assertThat(logs.lines())
                        .as("NO_ACCESS 在日志里应是可读标签而不是 -2147483648")
                        .anyMatch(line -> line.contains("tenant=NO_ACCESS"));
            }

            TenantContext.setTenantId(TENANT_B);
            try (LogWiretap logs = LogWiretap.on(SysidVisibilityInterceptor.class)) {
                assertThat(preHandle(String.valueOf(DRONE_A))).isFalse();
                assertThat(logs.lines()).anyMatch(line -> line.contains("tenant=" + TENANT_B));
            }
        }

        @Test
        @DisplayName("设备 Key 绑定了单台设备：只能寻址那一台，同租户的其它设备也不行")
        void deviceBoundApiKeyCanOnlyAddressItsOwnDevice() throws Exception {
            TenantContext.clear();
            // 租户 A 的设备 Key，绑定设备 1。设备 4 同属租户 A——只看租户的话它可见，
            // 所以这条断言专门钉「设备绑定」这条规则本身。
            ApiKeyContext.set("device-key", TENANT_A, null, null, DRONE_A);

            assertThat(preHandle(String.valueOf(DRONE_A))).isTrue();
            assertThat(preHandle(String.valueOf(DRONE_A2)))
                    .as("绑定设备 1 的 Key 不得操作同租户的设备 4")
                    .isFalse();
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(preHandle(String.valueOf(DRONE_B))).isFalse();
        }

        @Test
        @DisplayName("未绑定设备的 Key 不受设备绑定规则影响（只看租户可见性）")
        void tenantLevelApiKeyIsNotDeviceBound() throws Exception {
            TenantContext.clear();
            ApiKeyContext.set("tenant-key", TENANT_A, null, null, null);

            assertThat(preHandle(String.valueOf(DRONE_A))).isTrue();
            assertThat(preHandle(String.valueOf(DRONE_A2))).isTrue();
            assertThat(preHandle(String.valueOf(DRONE_B))).isFalse();
        }
    }

    // ------------------------------------------------------------------
    // 链路：经 SecurityInterceptorConfig 注册进真实 MVC 拦截器链，对真实控制器生效
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("MVC 拦截器链")
    class Chain {

        @Configuration
        @EnableWebMvc
        @Import(SecurityInterceptorConfig.class)
        static class Slice {

            /** 角色校验不在本测试范围内：放行桩（Mockito 对 boolean 默认返回 false，会把一切拦成 403）。 */
            private static <T> T passThrough(Class<T> type) {
                return mock(type, withSettings().defaultAnswer(invocation -> {
                    Class<?> returnType = invocation.getMethod().getReturnType();
                    if (returnType == boolean.class) {
                        return true;
                    }
                    return null;
                }));
            }

            @Bean DeviceRegistry deviceRegistry() { return newRegistry(); }

            @Bean RoleInterceptor roleInterceptor() { return passThrough(RoleInterceptor.class); }

            @Bean AuditInterceptor auditInterceptor() { return passThrough(AuditInterceptor.class); }

            @Bean SysidVisibilityInterceptor sysidVisibilityInterceptor(DeviceRegistry registry) {
                return new SysidVisibilityInterceptor(registry);
            }

            // 下游服务是 mock，由 setUp 预先建好放在静态字段里（@Configuration 的实例化时机早于本类的字段赋值）
            @Bean VideoStreamService videoStreamService() { return VIDEO_SERVICE; }

            @Bean OrbitJobManager orbitJobManager() { return ORBIT_JOBS; }

            @Bean VideoStreamController videoStreamController(VideoStreamService service) {
                return new VideoStreamController(service);
            }

            @Bean VisionController visionController(OrbitJobManager orbitJobs) {
                return new VisionController(mock(CaptureService.class), mock(OrbitService.class),
                        orbitJobs, mock(TargetTracker.class));
            }
        }

        private static VideoStreamService VIDEO_SERVICE;
        private static OrbitJobManager ORBIT_JOBS;

        private AnnotationConfigWebApplicationContext context;
        private MockMvc mockMvc;
        private VideoStreamService videoStreamService;
        private OrbitJobManager orbitJobs;

        @BeforeEach
        void setUp() {
            VIDEO_SERVICE = videoStreamService = mock(VideoStreamService.class);
            ORBIT_JOBS = orbitJobs = mock(OrbitJobManager.class);
            context = new AnnotationConfigWebApplicationContext();
            context.register(Slice.class);
            context.setServletContext(new MockServletContext());
            context.refresh();
            mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
            when(videoStreamService.getRtspUrl(DRONE_A)).thenReturn("rtsp://drone-a/live");
        }

        @AfterEach
        void tearDown() {
            context.close();
        }

        @Test
        @DisplayName("别租户对租户 A 的无人机启停视频流 / 下环绕飞行任务 ⇒ 404，下游不被触达")
        void otherTenantCannotControlForeignDrone() throws Exception {
            TenantContext.setTenantId(TENANT_B);

            mockMvc.perform(post("/api/v1/video-stream/" + DRONE_A + "/start"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error").value("sysid " + DRONE_A + " unknown or not visible"));
            mockMvc.perform(post("/api/v1/video-stream/" + DRONE_A + "/stop"))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/api/v1/video-stream/" + UNOWNED + "/start"))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/api/v1/vision/drones/" + DRONE_A + "/orbit")
                            .contentType("application/json").content("{\"lat\":30,\"lon\":120}"))
                    .andExpect(status().isNotFound());

            verifyNoInteractions(videoStreamService, orbitJobs);
        }

        @Test
        @DisplayName("本租户照常：读 URL 进入控制器")
        void ownTenantReachesController() throws Exception {
            TenantContext.setTenantId(TENANT_A);

            mockMvc.perform(get("/api/v1/video-stream/" + DRONE_A + "/url"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.url").value("rtsp://drone-a/live"));
        }

        @Test
        @DisplayName("不带 sysid 的路径不受影响")
        void pathsWithoutSysidAreUntouched() throws Exception {
            TenantContext.setTenantId(TENANT_B);

            mockMvc.perform(get("/api/v1/video-stream/active"))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("绕过尝试：十六进制 sysid（控制器会绑成 1）同样被守卫拦下")
        void hexEncodedSysidCannotBypassGuard() throws Exception {
            TenantContext.setTenantId(TENANT_B);

            mockMvc.perform(post("/api/v1/video-stream/0x1/start"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error").value("sysid 1 unknown or not visible"));
            // 内部空白：Spring 绑定时会忽略，守卫取到的必须是同一个值
            mockMvc.perform(post("/api/v1/video-stream/0x0%2001/start"))
                    .andExpect(status().isNotFound());

            verifyNoInteractions(videoStreamService);
        }

        @Test
        @DisplayName("解析不出来的 sysid：404 而不是放行给控制器")
        void unparseableSysidIsRejectedInChain() throws Exception {
            TenantContext.setTenantId(TENANT_B);

            mockMvc.perform(post("/api/v1/video-stream/not-a-number/start"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error").value("sysid unknown or not visible"));
            verifyNoInteractions(videoStreamService);
        }

        @Test
        @DisplayName("设备 Key 越出绑定设备：同租户也 404；绑定的那台照常")
        void deviceBoundApiKeyIsConfinedInChain() throws Exception {
            ApiKeyContext.set("device-key", TENANT_A, null, null, DRONE_A);

            // 设备 4 同属租户 A——仅看租户可见性的话它可见，这里专门钉「设备绑定」规则本身
            mockMvc.perform(get("/api/v1/video-stream/" + DRONE_A2 + "/url"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error").value("sysid " + DRONE_A2 + " unknown or not visible"));
            mockMvc.perform(get("/api/v1/video-stream/" + DRONE_A + "/url"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.url").value("rtsp://drone-a/live"));
        }
    }
}
