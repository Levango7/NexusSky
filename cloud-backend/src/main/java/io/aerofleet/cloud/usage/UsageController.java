package io.aerofleet.cloud.usage;

import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 计量台账 REST（计费前置）：按租户读取持久化用量快照。
 *
 * <pre>
 * GET /api/v1/usage  查询本租户计量历史（全局管理员返回全部租户）
 * </pre>
 *
 * <p>读权限 OBSERVER；按租户过滤（{@code TenantContext} 为 null
 * 的全局管理员返回全部租户快照）。
 */
@RestController
@RequestMapping("/api/v1/usage")
@RequireRole(Role.OBSERVER)
public class UsageController {

    private final UsageMeteringService service;

    public UsageController(UsageMeteringService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list() {
        Integer tenant = TenantContext.getEffectiveTenantId();
        List<UsageMeteringEntity> rows = service.historyOf(tenant);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenant);
        out.put("usage", rows.stream().map(UsageController::view).toList());
        return ResponseEntity.ok(out);
    }

    private static Map<String, Object> view(UsageMeteringEntity r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantId", r.getTenantId());
        m.put("periodDay", r.getPeriodDay().toString());
        m.put("sorties", r.getSorties());
        m.put("flightSeconds", r.getFlightSeconds());
        m.put("distanceM", r.getDistanceM());
        m.put("batteryUsedPct", r.getBatteryUsedPct());
        m.put("defects", r.getDefects());
        m.put("computedAt", r.getComputedAt());
        return m;
    }
}
