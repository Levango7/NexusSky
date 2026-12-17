package io.aerofleet.cloud.license;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link LicenseCapacityGuard}：任务下发前的并发机队上限。
 * License 关闭、未指定机数、maxConcurrentDrones<=0 时不拦；超限抛
 * {@link LicenseCapacityGuard.CapacityExceededException}（429）。
 */
@DisplayName("LicenseCapacityGuard 并发机队上限")
class LicenseCapacityGuardTest {

    private static LicenseInfo license(int maxConcurrent) {
        LicenseInfo info = new LicenseInfo();
        info.setLicenseId("LIC-1");
        info.setActive(true);
        info.setMaxConcurrentDrones(maxConcurrent);
        return info;
    }

    private static LicenseCapacityGuard guard(boolean enabled, LicenseInfo info) {
        LicenseService service = mock(LicenseService.class);
        when(service.getLicenseInfo()).thenReturn(info);
        return new LicenseCapacityGuard(service, enabled);
    }

    @Test
    @DisplayName("License 关闭时不拦")
    void disabledDoesNotEnforce() {
        assertThatCode(() -> guard(false, license(1)).ensureConcurrentDronesAllowed(99))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("maxConcurrentDrones=0 视为无限制")
    void zeroMeansUnlimited() {
        assertThatCode(() -> guard(true, license(0)).ensureConcurrentDronesAllowed(99))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("请求机数超过上限抛 CapacityExceededException")
    void overLimitThrows() {
        assertThatThrownBy(() -> guard(true, license(2)).ensureConcurrentDronesAllowed(3))
                .isInstanceOf(LicenseCapacityGuard.CapacityExceededException.class)
                .hasMessageContaining("maxConcurrentDrones=2")
                .hasMessageContaining("3 架");
    }

    @Test
    @DisplayName("等于上限放行；未指定机数（<=0）不占用额度")
    void atLimitAndUnspecifiedPass() {
        LicenseCapacityGuard g = guard(true, license(2));
        assertThatCode(() -> g.ensureConcurrentDronesAllowed(2)).doesNotThrowAnyException();
        assertThatCode(() -> g.ensureConcurrentDronesAllowed(0)).doesNotThrowAnyException();
        assertThatCode(() -> g.ensureConcurrentDronesAllowed(-1)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("LicenseInfo 为空时不在这里判（交给 LicenseInterceptor）")
    void nullInfoDoesNotThrow() {
        assertThatCode(() -> guard(true, null).ensureConcurrentDronesAllowed(99))
                .doesNotThrowAnyException();
    }
}
