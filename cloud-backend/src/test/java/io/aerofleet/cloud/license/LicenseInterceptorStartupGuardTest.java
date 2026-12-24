package io.aerofleet.cloud.license;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 启动守卫：prod + license.enabled=true + 空 license key ⇒ 拒绝启动（D1 裁决，2026-12-23）。
 * <p>
 * 为什么必须拒启：{@link LicenseService#loadLicense()} 在未配置 {@code aerofleet.license.key}
 * 时回落到「全模块、永不过期、设备/调用不限」的开发版授权；非 dev 模式下这意味着
 * 「忘配 license = 免费拿到完整版」且无任何报错——与占位串当真凭据同一类失效。
 * 守卫放在 {@link LicenseInterceptor} 构造器：它与 {@code LicenseService} 的
 * jwt-secret 守卫同口径（构造期抛 {@link IllegalStateException} → Spring 上下文启动失败）。
 */
@DisplayName("LicenseInterceptor 启动守卫：prod 空 license key 必须拒启")
class LicenseInterceptorStartupGuardTest {

    private static final String HMAC_SECRET = "test-hmac-secret-at-least-32-characters-long";

    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        // 与 Spring Boot 自动配置的 ObjectMapper 对齐（关闭 FAIL_ON_UNKNOWN_PROPERTIES）
        mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /** 构造一份可合法签发的 License（基础版模块集合，未过期，与档位绑定一致） */
    private LicenseInfo sampleLicense() {
        LicenseInfo info = new LicenseInfo();
        info.setTenantId("acme");
        info.setProductName("AeroFleet Cloud Standard");
        info.setMaxDevices(50);
        info.setModules(new HashSet<>(LicenseTier.modulesOf(LicenseTier.BASIC)));
        info.setActive(true);
        info.setIssuedAt(Instant.parse("2026-01-01T00:00:00Z"));
        info.setExpiryDate(Instant.parse("2030-01-01T00:00:00Z"));
        info.setIssuedTo("Acme Drone Co");
        info.setLicenseId("LIC-GUARD-0001");
        return info;
    }

    /** 与 LicenseService#parseSignedLicense 一致的 wire format：Base64(payload) + "." + Base64(sig) */
    private String issueKey(LicenseSigner issuer, LicenseInfo info) throws Exception {
        String payload = mapper.writeValueAsString(info);
        String signature = issuer.sign(info);
        return Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8))
                + "." + signature;
    }

    private LicenseService service(String licenseKey, String publicKeyBase64, boolean devMode) {
        return new LicenseService(licenseKey, HMAC_SECRET, devMode, publicKeyBase64, mapper);
    }

    @Test
    @DisplayName("prod + license.enabled=true + 空 key ⇒ 构造即抛 IllegalStateException（拒启）")
    void prodEnabledWithBlankKeyRefusesStartup() {
        LicenseService svc = service("", "", false);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new LicenseInterceptor(svc, new LicenseQuota(), true, false, mapper));
        assertTrue(e.getMessage().contains("AEROFLEET_LICENSE_KEY"),
                "报错必须点名注入环境变量 AEROFLEET_LICENSE_KEY，实际: " + e.getMessage());
        assertTrue(e.getMessage().contains("开发版"),
                "报错必须说明「空 key 回落到全量开发版授权」的后果，实际: " + e.getMessage());
    }

    @Test
    @DisplayName("空白串（trim 后为空）与 null 同罪——isUnlicensed 按 blank 判定")
    void whitespaceOnlyKeyAlsoRefusesStartup() {
        for (String blank : new String[] {"   ", "\t", null}) {
            LicenseService svc = service(blank, "", false);
            assertTrue(svc.isUnlicensed(), "空白 key 必须被判为 isUnlicensed");
            assertThrows(IllegalStateException.class,
                    () -> new LicenseInterceptor(svc, new LicenseQuota(), true, false, mapper),
                    "空白 key 也必须触发启动守卫: [" + blank + "]");
        }
    }

    @Test
    @DisplayName("dev 模式（dev-mode=true）保持宽松：空 key 仍可用开发版")
    void devModeWithBlankKeyStillStarts() {
        LicenseService svc = service("", "", true);
        assertDoesNotThrow(() -> new LicenseInterceptor(svc, new LicenseQuota(), true, true, mapper));
    }

    @Test
    @DisplayName("显式关闭 license.enabled=false（本地编排/集成测试的逃生阀）同样不触发守卫")
    void explicitDisabledWithBlankKeyStarts() {
        LicenseService svc = service("", "", false);
        assertDoesNotThrow(() -> new LicenseInterceptor(svc, new LicenseQuota(), false, false, mapper));
    }

    @Test
    @DisplayName("prod + 已配置合法 license + 配对公钥 ⇒ 正常构造，isUnlicensed=false")
    void prodWithValidSignedLicenseStarts() throws Exception {
        LicenseSigner issuer = new LicenseSigner(mapper);
        String key = issueKey(issuer, sampleLicense());
        LicenseService svc = service(key, issuer.getPublicKeyBase64(), false);

        assertFalse(svc.isUnlicensed(), "已配置合法签名 key 的 LicenseService 不应被判为未配置");
        assertDoesNotThrow(() -> new LicenseInterceptor(svc, new LicenseQuota(), true, false, mapper));
    }
}
