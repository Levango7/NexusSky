package io.aerofleet.cloud.security.chain;

import io.aerofleet.cloud.alarm.AlarmEvent;
import io.aerofleet.cloud.alarm.AlarmEventStore;
import io.aerofleet.cloud.delivery2.DeliveryTask2;
import io.aerofleet.cloud.delivery2.DeliveryTask2Repository;
import io.aerofleet.cloud.edge.EdgeCoordinationService;
import io.aerofleet.cloud.flightlog.FlightLogEntity;
import io.aerofleet.cloud.flightlog.FlightLogRepository;
import io.aerofleet.cloud.mapping.MappingTask;
import io.aerofleet.cloud.mapping.MappingTaskRepository;
import io.aerofleet.cloud.orch.entity.OrchestrationPlanEntity;
import io.aerofleet.cloud.orch.enums.PlanStatus;
import io.aerofleet.cloud.orch.repository.OrchestrationPlanRepository;
import io.aerofleet.cloud.security.JwtTokenProvider;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.twin.DigitalTwinService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 鉴权链级测试：以 dev-mode=false + rbac-enabled=true 启动完整过滤器链，
 * 验证「未认证被拒」「OBSERVER 越权被拒」「跨租户读被过滤」三类契约。
 * <p>
 * 存在理由：全仓其余测试都在 test profile（dev-mode=true → anyRequest().permitAll()、
 * rbac-enabled=false）下运行，因此 3760 个用例对鉴权面零覆盖。本类是第一条链级鉴权证据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "aerofleet.security.dev-mode=false",
        "aerofleet.security.rbac-enabled=true",
        "aerofleet.license.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:authchain-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "spring.cache.type=none",
        "aerofleet.udp-port=0",
        "aerofleet.device-registry.persist=false",
        "aerofleet.flightlog.persist-to-db=true",
        "aerofleet.flightlog.dir=./flight-logs-chain-test",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
        // Prometheus 导出开关（Boot 3 新前缀；旧 management.metrics.export.prometheus.* 已移除）
        "management.prometheus.metrics.export.enabled=true",
        // test classpath 的 application.properties 遮蔽了主配置，暴露清单默认只剩 health；
        // 这里显式对齐生产值，否则 /actuator/prometheus 在测试里直接 404，白名单无法验证。
        "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
})
@DisplayName("鉴权链：401 / 403 / 跨租户读过滤")
class HttpAuthChainTest {

    /** 属于本测试的两个租户，DB 中无需真实租户行（tenant_id 为普通列）。 */
    private static final int TENANT_A = 7101;
    private static final int TENANT_B = 7102;
    /** 本测试专用的设备 sysid（注册进 DeviceRegistry 并指派给 TENANT_A）。 */
    private static final int DEVICE_SYSID = 7199;

    @Autowired
    private MockMvc mvc;


    @Autowired
    private JwtTokenProvider tokens;

    @Autowired
    private io.aerofleet.cloud.gateway.DeviceRegistry registry;

    @Autowired
    private AlarmEventStore alarmStore;

    @Autowired
    private io.aerofleet.cloud.alarm.AlarmEventRepository alarmEventRepository;

    @Autowired
    private FlightLogRepository flightLogRepository;

    @Autowired
    private OrchestrationPlanRepository planRepository;

    @Autowired
    private DeliveryTask2Repository deliveryRepository;

    @Autowired
    private MappingTaskRepository mappingRepository;

    @Autowired
    private EdgeCoordinationService edgeService;

    @Autowired
    private DigitalTwinService twinService;

    private String bearerA;
    private String bearerB;
    private String bearerObserver;

    @BeforeEach
    void setUp() {
        // 报警事件是 JPA 存储、跨用例累积：本类的计数断言（total==1/0）必须从空表开始。
        // 不删的话，任何新增用例写入的事件都会污染既有断言——这次就是我加 ACK 用例才暴露。
        alarmEventRepository.deleteAll();
        flightLogRepository.deleteAll();
        planRepository.deleteAll();
        deliveryRepository.deleteAll();
        mappingRepository.deleteAll();

        bearerA = bearer(Role.OPERATOR, TENANT_A);
        bearerB = bearer(Role.OPERATOR, TENANT_B);
        bearerObserver = bearer(Role.OBSERVER, TENANT_A);
    }

    private String bearer(Role role, Integer tenantId) {
        return "Bearer " + tokens.generateToken("chain-user-" + tenantId + "-" + role,
                role, tenantId, Duration.ofMinutes(10));
    }

    // ==================== 1. 匿名访问必须被拒 ====================

    @Test
    @DisplayName("未携带凭据访问业务端点一律 401")
    void anonymousRequestsAreRejected() throws Exception {
        List<String> endpoints = List.of(
                "/api/v1/drones",
                "/api/v1/alarms/events",
                "/api/v1/flightlog",
                "/api/v1/orch/plans",
                "/api/v1/delivery2/tasks",
                "/api/v1/mapping/tasks",
                "/api/v1/show/formations",
                "/api/v1/geofence/zones");

        for (String endpoint : endpoints) {
            mvc.perform(get(endpoint))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    @DisplayName("CSRF 前提复核：Cookie 不携带凭据——伪造 JSESSIONID 的写请求仍 401，且响应不下发 Set-Cookie")
    void csrfPremise_noAmbientCookieCredential() throws Exception {
        // SecurityConfig 两处 csrf.disable() 的唯一正当理由是「浏览器不会自动附带凭据」：
        // 凭据只来自 Authorization / X-API-Key 头，会话策略 STATELESS。这条把它钉成机器断言——
        // 将来任何人改成 cookie/会话型凭据（httpBasic / formLogin / rememberMe / 把 JWT 放 cookie），
        // 下面两个断言会先红，届时 csrf.disable() 必须撤掉，而不是让告警静默着。
        List<String> writeEndpoints = List.of(
                "/api/v1/alarms/events",
                "/api/v1/orch/plans",
                "/api/v1/delivery2/tasks");

        for (String endpoint : writeEndpoints) {
            mvc.perform(post(endpoint).header("Cookie", "JSESSIONID=csrf-probe-0001"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().doesNotExist("Set-Cookie"));
        }
    }

    @Test
    @DisplayName("健康检查仍允许匿名（白名单未被扩大）")
    void healthStaysAnonymous() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("指标端点匿名可抓取，而业务端点依然拒绝匿名（白名单只放指标，不放业务）")
    void metricsStayAnonymousWhileBusinessStillRejected() throws Exception {
        // 指标端点匿名可达（Prometheus 抓取不带凭据）；业务端点仍必须认证。
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
        mvc.perform(get("/actuator/metrics")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/drones")).andExpect(status().isUnauthorized());
    }

    // ==================== 2. OBSERVER 不得触达写端点 ====================

    @Test
    @DisplayName("OBSERVER 不得触达调度配置/围栏删除/编队创建")
    void observerCannotReachPrivilegedWriteEndpoints() throws Exception {
        // 修复前这三个写端点没有任何 @RequireRole（拦截器「无注解=放行」），
        // 实测 OBSERVER 也能触发（expected 403 but was 200）；此处钉住分档，防止注解被摘掉。
        mvc.perform(put("/api/v1/autodispatch/config")
                        .header("Authorization", bearerObserver)
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isForbidden());

        mvc.perform(delete("/api/v1/geofence/zones/999999")
                        .header("Authorization", bearerObserver))
                .andExpect(status().isForbidden());

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/formation")
                        .header("Authorization", bearerObserver)
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isForbidden());
    }

    // ==================== 3. 跨租户读必须被过滤 ====================

    @Test
    @DisplayName("他租户报警事件不可见")
    void alarmEventsAreTenantScoped() throws Exception {
        AlarmEvent event = new AlarmEvent();
        event.setId("chain-alarm-1");
        event.setSourceDeviceId("chain-dev-1");
        event.setEventType(AlarmEvent.EventType.INTRUSION);
        event.setSeverity(AlarmEvent.Severity.CRITICAL);
        event.setDescription("chain-test alarm");
        event.setTimestampMs(System.currentTimeMillis());
        event.setTenantId(TENANT_A);
        alarmStore.store(event);

        mvc.perform(get("/api/v1/alarms/events")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));

        mvc.perform(get("/api/v1/alarms/events")
                        .header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    @DisplayName("他租户飞行日志不可见")
    void flightLogsAreTenantScoped() throws Exception {
        FlightLogEntity logA = new FlightLogEntity();
        logA.setTimestamp(Instant.now());
        logA.setType("alert");
        logA.setSysid(7101);
        logA.setText("chain-test log for tenant A");
        logA.setTenantId(TENANT_A);
        flightLogRepository.save(logA);

        mvc.perform(get("/api/v1/flightlog")
                        .header("Authorization", bearerA)
                        .param("sysid", "7101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

        mvc.perform(get("/api/v1/flightlog")
                        .header("Authorization", bearerB)
                        .param("sysid", "7101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    @DisplayName("他租户编排计划不可见")
    void orchPlansAreTenantScoped() throws Exception {
        OrchestrationPlanEntity plan = new OrchestrationPlanEntity();
        plan.setName("chain-plan-A");
        plan.setStatus(PlanStatus.DRAFT);
        plan.setResourcePool("[]");
        plan.setTenantId(TENANT_A);
        planRepository.save(plan);

        mvc.perform(get("/api/v1/orch/plans")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

        mvc.perform(get("/api/v1/orch/plans")
                        .header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    @DisplayName("他租户配送任务不可见")
    void deliveryTasksAreTenantScoped() throws Exception {
        DeliveryTask2 task = new DeliveryTask2();
        task.setId("chain-delivery-A");
        task.setTenantId(TENANT_A);
        deliveryRepository.save(task);

        mvc.perform(get("/api/v1/delivery2/tasks")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id=='chain-delivery-A')]").isNotEmpty());

        mvc.perform(get("/api/v1/delivery2/tasks")
                        .header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    @DisplayName("他租户测绘任务不可见")
    void mappingTasksAreTenantScoped() throws Exception {
        MappingTask task = new MappingTask();
        task.setId("chain-mapping-A");
        task.setName("chain-mapping-A");
        task.setType(io.aerofleet.cloud.mapping.MappingType.ORTHO_PHOTO);
        task.setStatus(MappingTask.Status.PENDING);
        task.setTenantId(TENANT_A);
        mappingRepository.save(task);

        mvc.perform(get("/api/v1/mapping/tasks")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

        mvc.perform(get("/api/v1/mapping/tasks")
                        .header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    @DisplayName("无租户归属的 OPERATOR 不再等价全局管理员（P0-2）")
    void tenantlessOperatorSeesNoTenantData() throws Exception {
        registry.registerIfAbsent(DEVICE_SYSID);
        registry.assignTenant(DEVICE_SYSID, TENANT_A);

        String tenantlessOperator = "Bearer " + tokens.generateToken("tenantless-op",
                Role.OPERATOR, null, Duration.ofMinutes(10));

        // 归属本租户的人看得到
        mvc.perform(get("/api/v1/drones").header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.sysid==" + DEVICE_SYSID + ")]").isNotEmpty());

        // 无 tenant_id claim 的 OPERATOR：既不是任何租户，也不该是全局管理员
        mvc.perform(get("/api/v1/drones").header("Authorization", tenantlessOperator))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mvc.perform(get("/api/v1/alarms/events").header("Authorization", tenantlessOperator))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    @DisplayName("无租户归属的 ADMIN 才是显式全局管理员（P0-2 的另一半）")
    void tenantlessAdminIsGlobalScope() throws Exception {
        registry.registerIfAbsent(DEVICE_SYSID);
        registry.assignTenant(DEVICE_SYSID, TENANT_A);

        String tenantlessAdmin = "Bearer " + tokens.generateToken("tenantless-admin",
                Role.ADMIN, null, Duration.ofMinutes(10));

        mvc.perform(get("/api/v1/drones").header("Authorization", tenantlessAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.sysid==" + DEVICE_SYSID + ")]").isNotEmpty());
    }

    @Test
    @DisplayName("按 ID 直取他租户资源必须 404（IDOR）")
    void directIdAccessToOtherTenantIsNotFound() throws Exception {
        OrchestrationPlanEntity plan = new OrchestrationPlanEntity();
        plan.setName("chain-plan-idor");
        plan.setStatus(PlanStatus.DRAFT);
        plan.setResourcePool("[]");
        plan.setTenantId(TENANT_A);
        planRepository.save(plan);

        mvc.perform(get("/api/v1/orch/plans/" + plan.getPlanId())
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/v1/orch/plans/" + plan.getPlanId())
                        .header("Authorization", bearerA))
                .andExpect(status().isOk());
    }

    // ==================== 4. 跨租户「动作」必须被拒（写路径 IDOR） ====================
    // 读侧过滤完好并不代表写侧安全：alarm ack / orch 生命周期 / delivery2 动作端点
    // 曾各自直接 findById，于是「看不见」的资源仍可被改写。每条都配一个本租户的
    // 正向断言——否则「一律 404」的坏门禁同样能通过负向断言。

    @Test
    @DisplayName("他租户不能确认（ACK）我的报警，且报警保持未确认")
    void alarmAckAcrossTenantIsRejected() throws Exception {
        AlarmEvent event = new AlarmEvent();
        event.setId("chain-ack-A");
        event.setSourceDeviceId("chain-dev-ack");
        event.setEventType(AlarmEvent.EventType.INTRUSION);
        event.setSeverity(AlarmEvent.Severity.CRITICAL);
        event.setDescription("chain-test ack target");
        event.setTimestampMs(System.currentTimeMillis());
        event.setTenantId(TENANT_A);
        alarmStore.store(event);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/alarms/events/chain-ack-A/ack")
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());

        // 关键断言：不是「返回了 404」就算过，要确证资源没被改写
        org.junit.jupiter.api.Assertions.assertFalse(
                alarmStore.getById("chain-ack-A").isAcknowledged(),
                "他租户 ACK 被拒后事件仍应为未确认");

        // 正向对照：归属租户自己 ACK 必须成功（防止把门禁写成恒 404）
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/alarms/events/chain-ack-A/ack")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk());
        org.junit.jupiter.api.Assertions.assertTrue(
                alarmStore.getById("chain-ack-A").isAcknowledged());
    }

    @Test
    @DisplayName("他租户不能中止我的编排计划、不能读我的步骤进度")
    void orchActionsAcrossTenantAreRejected() throws Exception {
        OrchestrationPlanEntity plan = new OrchestrationPlanEntity();
        plan.setName("chain-plan-action");
        plan.setStatus(PlanStatus.DRAFT);
        plan.setResourcePool("[]");
        plan.setTenantId(TENANT_A);
        planRepository.save(plan);
        Long planId = plan.getPlanId();

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/orch/plans/" + planId + "/abort")
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/orch/plans/" + planId + "/progress")
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        org.junit.jupiter.api.Assertions.assertEquals(PlanStatus.DRAFT,
                planRepository.findById(planId).orElseThrow().getStatus(),
                "他租户中止被拒后计划状态不应改变");

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/orch/plans/" + planId + "/abort")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk());
        org.junit.jupiter.api.Assertions.assertEquals(PlanStatus.ABORTED,
                planRepository.findById(planId).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("他租户不能启动我的配送任务、不能取我的路线")
    void deliveryActionsAcrossTenantAreRejected() throws Exception {
        DeliveryTask2 task = new DeliveryTask2();
        task.setId("chain-delivery-action");
        task.setStatus(DeliveryTask2.Status.PENDING);
        task.setTenantId(TENANT_A);
        deliveryRepository.save(task);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/delivery2/tasks/chain-delivery-action/start")
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/delivery2/tasks/chain-delivery-action/route")
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        org.junit.jupiter.api.Assertions.assertEquals(DeliveryTask2.Status.PENDING,
                deliveryRepository.findById("chain-delivery-action").orElseThrow().getStatus(),
                "他租户 start 被拒后任务状态不应改变");

        // 正向对照：归属租户中止（不依赖 statusTracker/降落点的最简动作）必须成功
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/delivery2/tasks/chain-delivery-action/abort")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk());
        org.junit.jupiter.api.Assertions.assertEquals(DeliveryTask2.Status.ABORTED,
                deliveryRepository.findById("chain-delivery-action").orElseThrow().getStatus());
    }

    @Test
    @DisplayName("无归属报警对具体租户不可见，也不能被其确认")
    void unassignedAlarmIsUnackable() throws Exception {
        AlarmEvent orphan = new AlarmEvent();
        orphan.setId("chain-ack-orphan");
        orphan.setSourceDeviceId("chain-dev-orphan");
        orphan.setEventType(AlarmEvent.EventType.INTRUSION);
        orphan.setSeverity(AlarmEvent.Severity.WARN);
        orphan.setDescription("chain-test unassigned alarm");
        orphan.setTimestampMs(System.currentTimeMillis());
        alarmStore.store(orphan);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/alarms/events/chain-ack-orphan/ack")
                        .header("Authorization", bearerA))
                .andExpect(status().isNotFound());
        AlarmEvent reloaded = alarmStore.getById("chain-ack-orphan");
        org.junit.jupiter.api.Assertions.assertNotNull(reloaded, "全局视角应能看到该事件");
        org.junit.jupiter.api.Assertions.assertFalse(reloaded.isAcknowledged(),
                "未归属事件不得被任何具体租户确认");
    }

    // ==================== 5. 跨租户录制登记隔离（video-fusion） ====================
    // 录制登记簿曾是完全全局的：start 不记租户、stop/list/activeCount 全局可见，
    // 于是他租户能停掉本租户的录制、能在列表里看到本租户的登记。
    // 与第 4 节同一约定：负向断言必须配本租户正向对照，否则「恒 404」的坏门禁也算绿。

    @Test
    @DisplayName("他租户看不到我的录制登记、也不能停我的录制（video-fusion 隔离）")
    void recordingRegistryIsTenantScoped() throws Exception {
        registry.registerIfAbsent(DEVICE_SYSID);
        registry.assignTenant(DEVICE_SYSID, TENANT_A);

        mvc.perform(post("/api/v1/video-fusion/recording/" + DEVICE_SYSID + "/start")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk());

        // B 的列表与计数：看不到 A 的登记
        mvc.perform(get("/api/v1/video-fusion/recording").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(0))
                .andExpect(jsonPath("$.recordings.length()").value(0));

        // B 不能停 A 的录制（404 而非 200）
        mvc.perform(post("/api/v1/video-fusion/recording/" + DEVICE_SYSID + "/stop")
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());

        // B 连对 A 的无人机发起录制都做不到（resolveSourceType 已按租户过滤）
        mvc.perform(post("/api/v1/video-fusion/recording/" + DEVICE_SYSID + "/start")
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());

        // NO_ACCESS 哨兵租户看不到任何录制登记（哨兵永不等于任何 tenantId）
        String tenantlessOperator = "Bearer " + tokens.generateToken("tenantless-op-vf",
                Role.OPERATOR, null, Duration.ofMinutes(10));
        mvc.perform(get("/api/v1/video-fusion/recording").header("Authorization", tenantlessOperator))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(0));

        // 全局管理员（无租户 claim 的 ADMIN）看全部——null 语义的另一半
        String tenantlessAdmin = "Bearer " + tokens.generateToken("tenantless-admin-vf",
                Role.ADMIN, null, Duration.ofMinutes(10));
        mvc.perform(get("/api/v1/video-fusion/recording").header("Authorization", tenantlessAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1));

        // 正向对照：A 仍能停掉自己的录制（证明条目一直在，且门禁不是恒 404）
        mvc.perform(post("/api/v1/video-fusion/recording/" + DEVICE_SYSID + "/stop")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/video-fusion/recording").header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(0));
    }

    @Test
    @DisplayName("链级：租户 ADMIN 可读本租户审计（V52 作用域），轮换全局签名密钥仍 403；全局 ADMIN 可读全平台")
    void tenantAdminCannotUseGlobalAdminSurfaces() throws Exception {
        String tenantAdmin = "Bearer " + tokens.generateToken("chain-tenant-admin",
                Role.ADMIN, TENANT_A, Duration.ofMinutes(10));
        String globalAdmin = "Bearer " + tokens.generateToken("chain-global-admin",
                Role.ADMIN, null, Duration.ofMinutes(10));

        // V52：审计读取按租户作用域——租户 ADMIN 读本租户（可能为空但 200），不再整体 403；
        // 全局 ADMIN 读全平台。写侧（轮换全局签名密钥）仍要求全局作用域。
        mvc.perform(get("/api/v1/audit/logs").header("Authorization", tenantAdmin))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/audit/logs").header("Authorization", globalAdmin))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/mavlink/signing/keys/1/rotate")
                        .header("Authorization", tenantAdmin)
                        .contentType("application/json")
                        .content("{\"key\":\"chain-noop\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("链级：regulator 写/详情与 edge/twin 读按设备租户隔离（正交正向对照）")
    void tenantScopedServicesRejectCrossTenantDeviceAccess() throws Exception {
        int owned = 7201;
        int foreign = 7202;
        registry.registerIfAbsent(owned);
        registry.assignTenant(owned, TENANT_A);
        registry.registerIfAbsent(foreign);
        registry.assignTenant(foreign, TENANT_B);
        edgeService.submitResult(owned, "chain-edge-owned", "detection",
                java.util.Map.of("confidence", 0.9));
        twinService.syncTwin(owned, 30.0, 120.0, 50.0, 90.0, 10.0, 80.0);

        mvc.perform(post("/api/v1/regulator/verify")
                        .header("Authorization", bearerB)
                        .contentType("application/json")
                        .content("{\"sysid\":" + owned
                                + ",\"productSerialNo\":\"SN\",\"realNameCertNo\":\"CERT\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/regulator/status/" + owned)
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/v1/edge/fusion/" + owned).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/edge/tasks").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$['" + owned + "']").doesNotExist());
        mvc.perform(get("/api/v1/twin/state").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.sysid==" + owned + ")]").isEmpty());

        // 正向对照：A 看得到自己的 edge 结果与孪生态，排除"过滤恒 404/恒空"的假绿。
        mvc.perform(get("/api/v1/edge/fusion/" + owned).header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].taskId").value("chain-edge-owned"));
        mvc.perform(get("/api/v1/twin/state/" + owned).header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sysid").value(owned));
    }

    @Test
    @DisplayName("链级 D4：全局基础设施视图（mesh 拓扑/链路、基站列表/切换历史、RID 全量、应急指挥列表）仅 ADMIN")
    void globalInfrastructureViewsAreAdminOnly() throws Exception {
        String[] adminOnlyPaths = {
                "/api/v1/mesh/topology", "/api/v1/mesh/links",
                "/api/v1/celltowers", "/api/v1/celltowers/handovers",
                "/api/v1/rid/status", "/api/v1/emergency-command"
        };
        String tenantAdmin = "Bearer " + tokens.generateToken("chain-admin-d4",
                Role.ADMIN, TENANT_A, Duration.ofMinutes(10));

        for (String path : adminOnlyPaths) {
            // OPERATOR（bearerA）与 OBSERVER 一律 403——这些列表无租户过滤，收紧到 ADMIN。
            mvc.perform(get(path).header("Authorization", bearerA))
                    .andExpect(status().isForbidden());
            mvc.perform(get(path).header("Authorization", bearerObserver))
                    .andExpect(status().isForbidden());
            // 正向对照：ADMIN 真的能读（排除"全拒绝"式假绿——注解误配成 401/500 会暴露）。
            mvc.perform(get(path).header("Authorization", tenantAdmin))
                    .andExpect(status().isOk());
        }
    }
}
