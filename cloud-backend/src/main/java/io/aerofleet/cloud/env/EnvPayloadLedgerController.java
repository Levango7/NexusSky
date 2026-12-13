package io.aerofleet.cloud.env;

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
 * 遥感设备环境源历史台账 REST（计费第 7 刀）：按租户读取
 * 持久化的遥感载荷设备环境日快照。
 *
 * <pre>
 * GET /api/v1/payload-env  查询本租户遥感设备环境历史（全局管理员返回全部租户）
 * </pre>
 *
 * <p>读权限 OBSERVER；按租户过滤（{@code TenantContext} 为
 * null 的全局管理员返回全部租户快照）。
 */
@RestController
@RequestMapping("/api/v1/payload-env")
@RequireRole(Role.OBSERVER)
public class EnvPayloadLedgerController {

    private final EnvPayloadLedgerService service;

    public EnvPayloadLedgerController(EnvPayloadLedgerService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list() {
        Integer tenant = TenantContext.getEffectiveTenantId();
        List<EnvPayloadLedgerEntity> rows = service.historyOf(tenant);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenant);
        out.put("payloadEnv", rows.stream()
                .map(EnvPayloadLedgerController::view).toList());
        return ResponseEntity.ok(out);
    }

    private static Map<String, Object> view(EnvPayloadLedgerEntity r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantId", r.getTenantId());
        m.put("periodDay", r.getPeriodDay().toString());
        m.put("sampleCount", r.getSampleCount());
        m.put("droneCount", r.getDroneCount());
        m.put("avgDeviceTempC", r.getAvgDeviceTempC());
        m.put("maxDeviceTempC", r.getMaxDeviceTempC());
        m.put("avgHumidity", r.getAvgHumidity());
        m.put("avgWindResistance", r.getAvgWindResistance());
        m.put("maxWindResistance", r.getMaxWindResistance());
        m.put("dominantPayloadType", r.getDominantPayloadType());
        m.put("computedAt", r.getComputedAt());
        return m;
    }
}
