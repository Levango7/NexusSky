package io.aerofleet.cloud.license;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LicenseQuota} 的计数语义：精确到上限、<=0 无限制、UTC 跨日重置、按 License 隔离。
 */
@DisplayName("LicenseQuota 每日 API 配额")
class LicenseQuotaTest {

    private static LicenseInfo license(String id) {
        LicenseInfo info = new LicenseInfo();
        info.setLicenseId(id);
        info.setTenantId("42");
        return info;
    }

    /** 可拨动的测试时钟。 */
    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advanceTo(Instant instant) {
            this.now = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    @DisplayName("恰好放行 limit 次，之后拒绝且计数不再增长")
    void allowsExactlyLimit() {
        LicenseQuota quota = new LicenseQuota(
                Clock.fixed(Instant.parse("2026-12-16T10:00:00Z"), ZoneOffset.UTC));
        LicenseInfo lic = license("LIC-1");

        assertThat(quota.tryAcquire(lic, 2)).isTrue();
        assertThat(quota.tryAcquire(lic, 2)).isTrue();
        assertThat(quota.tryAcquire(lic, 2)).isFalse();
        assertThat(quota.tryAcquire(lic, 2)).isFalse();
        assertThat(quota.used(lic)).isEqualTo(2);
    }

    @Test
    @DisplayName("limit<=0 视为无限制（开发版）")
    void nonPositiveLimitIsUnlimited() {
        LicenseQuota quota = new LicenseQuota();
        LicenseInfo lic = license("LIC-1");

        for (int i = 0; i < 100; i++) {
            assertThat(quota.tryAcquire(lic, 0)).isTrue();
        }
        assertThat(quota.used(lic)).isZero();
    }

    @Test
    @DisplayName("UTC 跨日自动重置")
    void resetsOnNextUtcDay() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-16T23:59:00Z"));
        LicenseQuota quota = new LicenseQuota(clock);
        LicenseInfo lic = license("LIC-1");

        assertThat(quota.tryAcquire(lic, 1)).isTrue();
        assertThat(quota.tryAcquire(lic, 1)).isFalse();

        clock.advanceTo(Instant.parse("2026-12-17T00:01:00Z"));
        assertThat(quota.tryAcquire(lic, 1)).isTrue();
        assertThat(quota.used(lic)).isEqualTo(1);
    }

    @Test
    @DisplayName("不同 License 的计数互不影响")
    void countsAreIsolatedByLicense() {
        LicenseQuota quota = new LicenseQuota();
        LicenseInfo a = license("LIC-A");
        LicenseInfo b = license("LIC-B");

        assertThat(quota.tryAcquire(a, 1)).isTrue();
        assertThat(quota.tryAcquire(a, 1)).isFalse();
        assertThat(quota.tryAcquire(b, 1)).isTrue();
        assertThat(quota.used(a)).isEqualTo(1);
        assertThat(quota.used(b)).isEqualTo(1);
    }

    @Test
    @DisplayName("licenseId 缺失时按 tenant 隔离，仍缺则归 anonymous")
    void fallsBackToTenantThenAnonymous() {
        LicenseQuota quota = new LicenseQuota();

        LicenseInfo byTenant = new LicenseInfo();
        byTenant.setTenantId("7");
        assertThat(quota.tryAcquire(byTenant, 1)).isTrue();
        assertThat(quota.tryAcquire(byTenant, 1)).isFalse();

        assertThat(quota.tryAcquire(null, 1)).isTrue();
        assertThat(quota.tryAcquire(null, 1)).isFalse();
    }
}
