package io.aerofleet.cloud.license;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * License 每日 API 调用配额计数器。
 *
 * <p>{@link LicenseInfo#getMaxApiCallsPerDay()} 从签发面早就存在，但此前没有任何执行点：
 * 客户把 {@code maxApiCallsPerDay} 写成 1000 也不会被拦，三档定价里的「调用量」维度
 * 事实上不可执行。本类补上这个执行点，由 {@link LicenseInterceptor} 在每次业务请求前调用。
 *
 * <p><b>计数口径</b>：只累计通过 License 有效期与模块校验的<b>业务</b>请求（白名单路径
 * 如登录/健康/OpenAPI 不计数）。{@code maxApiCallsPerDay <= 0} 视为无限制（开发版）。
 *
 * <p><b>边界</b>：计数在进程内，按 UTC 自然日滚动。单实例部署是精确值；多副本部署会
 * 变成「每副本一份配额」。License 本身按部署签发，当前部署形态是单实例；若将来上多副本，
 * 必须把计数改为共享存储（Redis/DB）后再宣称配额精度。
 */
@Component
public class LicenseQuota {

    private record Bucket(LocalDate day, ConcurrentHashMap<String, AtomicInteger> counts) {
        Bucket(LocalDate day) {
            this(day, new ConcurrentHashMap<>());
        }
    }

    private final Clock clock;
    private final AtomicReference<Bucket> bucket;

    /** Spring 用：UTC 自然日。 */
    public LicenseQuota() {
        this(Clock.systemUTC());
    }

    /** 测试用：可注入固定时钟验证跨日重置。 */
    LicenseQuota(Clock clock) {
        this.clock = clock;
        this.bucket = new AtomicReference<>(new Bucket(LocalDate.now(clock)));
    }

    /**
     * 尝试消费一次配额。
     *
     * @param license License 信息（取 licenseId 作为计数键）
     * @param limit   每日上限；{@code <=0} 视为无限制
     * @return true=未超限（并已计数）；false=已超限（不再计数）
     */
    public boolean tryAcquire(LicenseInfo license, int limit) {
        if (limit <= 0) {
            return true;
        }
        Bucket current = rollIfNeeded();
        AtomicInteger counter = current.counts().computeIfAbsent(keyOf(license),
                k -> new AtomicInteger());
        // getAndUpdate 保证并发下每个请求看到不同的 before 值；超过上限后不再自增，
        // 这样 used() 不会越过 limit，也不会因为多线程同时 +1 而多放行。
        int before = counter.getAndUpdate(n -> n < limit ? n + 1 : n);
        return before < limit;
    }

    /** 当前计数（测试/诊断用）。 */
    int used(LicenseInfo license) {
        Bucket current = rollIfNeeded();
        AtomicInteger counter = current.counts().get(keyOf(license));
        return counter == null ? 0 : counter.get();
    }

    private Bucket rollIfNeeded() {
        LocalDate today = LocalDate.now(clock);
        Bucket current = bucket.get();
        if (!current.day().equals(today)) {
            bucket.compareAndSet(current, new Bucket(today));
            current = bucket.get();
        }
        return current;
    }

    private static String keyOf(LicenseInfo license) {
        if (license == null) {
            return "anonymous";
        }
        String id = license.getLicenseId();
        if (id != null && !id.isBlank()) {
            return id;
        }
        String tenant = license.getTenantId();
        return tenant != null && !tenant.isBlank() ? "tenant:" + tenant : "anonymous";
    }
}
