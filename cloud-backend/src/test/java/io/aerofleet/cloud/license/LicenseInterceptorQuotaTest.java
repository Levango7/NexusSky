package io.aerofleet.cloud.license;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link LicenseInterceptor} 对每日配额的接线：业务路径计满后 429，白名单路径不计数，
 * License 无效仍先 403（配额不先于授权判定）。
 */
@DisplayName("LicenseInterceptor 每日配额接线")
class LicenseInterceptorQuotaTest {

    private LicenseService service;
    private LicenseInfo info;
    private LicenseInterceptor interceptor;

    @BeforeEach
    void setUp() {
        service = mock(LicenseService.class);
        info = new LicenseInfo();
        info.setLicenseId("LIC-1");
        info.setTenantId("42");
        info.setActive(true);
        info.setModules(Set.of("core"));
        info.setMaxApiCallsPerDay(1);
        when(service.getLicenseInfo()).thenReturn(info);
        when(service.validateLicense(any(LicenseInfo.class))).thenReturn(true);
        interceptor = new LicenseInterceptor(service, new LicenseQuota(), true, false,
                new ObjectMapper());
    }

    private static MockHttpServletRequest request(String uri) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
        return req;
    }

    @Test
    @DisplayName("业务路径第 2 次调用 429，错误体说明配额")
    void businessPathIsLimited() throws Exception {
        MockHttpServletResponse first = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request("/api/v1/drones/1"), first, new Object()))
                .isTrue();

        MockHttpServletResponse second = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request("/api/v1/drones/1"), second, new Object()))
                .isFalse();
        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(second.getContentAsString()).contains("License Quota Exceeded");
    }

    @Test
    @DisplayName("白名单路径不消耗也不受配额影响")
    void whitelistPathsAreNotCounted() throws Exception {
        assertThat(interceptor.preHandle(request("/api/v1/drones/1"),
                new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(interceptor.preHandle(request("/api/v1/drones/1"),
                new MockHttpServletResponse(), new Object())).isFalse();

        for (int i = 0; i < 3; i++) {
            assertThat(interceptor.preHandle(request("/api/v1/health"),
                    new MockHttpServletResponse(), new Object()))
                    .as("健康检查不应被业务配额拦截")
                    .isTrue();
        }
    }

    @Test
    @DisplayName("CORS 预检不消耗配额")
    void optionsPreflightIsNotCounted() throws Exception {
        assertThat(interceptor.preHandle(new MockHttpServletRequest("GET", "/api/v1/drones/1"),
                new MockHttpServletResponse(), new Object())).isTrue();

        MockHttpServletResponse preflight = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(new MockHttpServletRequest("OPTIONS", "/api/v1/drones/1"),
                preflight, new Object())).isTrue();

        assertThat(interceptor.preHandle(new MockHttpServletRequest("GET", "/api/v1/drones/1"),
                new MockHttpServletResponse(), new Object())).isFalse();
    }

    @Test
    @DisplayName("License 无效时先 403，不消耗配额")
    void invalidLicenseStays403() throws Exception {
        when(service.validateLicense(any(LicenseInfo.class))).thenReturn(false);

        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request("/api/v1/drones/1"), resp, new Object()))
                .isFalse();
        assertThat(resp.getStatus()).isEqualTo(403);
    }
}
