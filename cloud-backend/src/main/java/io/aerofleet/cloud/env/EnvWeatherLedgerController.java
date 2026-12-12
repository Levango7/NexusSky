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
 * 环境气象条件历史台账 REST（计费第 6 刀）：按租户读取
 * 持久化的环境气象日快照。
 *
 * <pre>
 * GET /api/v1/env-weather  查询本租户环境气象历史（全局管理员返回全部租户）
 * </pre>
 *
 * <p>读权限 OBSERVER；按租户过滤（{@code TenantContext} 为
 * null 的全局管理员返回全部租户快照）。
 */
@RestController
@RequestMapping("/api/v1/env-weather")
@RequireRole(Role.OBSERVER)
public class EnvWeatherLedgerController {

    private final EnvWeatherLedgerService service;

    public EnvWeatherLedgerController(EnvWeatherLedgerService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list() {
        Integer tenant = TenantContext.getEffectiveTenantId();
        List<EnvWeatherLedgerEntity> rows = service.historyOf(tenant);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenant);
        out.put("envWeather", rows.stream()
                .map(EnvWeatherLedgerController::view).toList());
        return ResponseEntity.ok(out);
    }

    private static Map<String, Object> view(EnvWeatherLedgerEntity r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantId", r.getTenantId());
        m.put("periodDay", r.getPeriodDay().toString());
        m.put("sampleCount", r.getSampleCount());
        m.put("droneCount", r.getDroneCount());
        m.put("clearCount", r.getClearCount());
        m.put("cloudyCount", r.getCloudyCount());
        m.put("rainCount", r.getRainCount());
        m.put("snowCount", r.getSnowCount());
        m.put("fogCount", r.getFogCount());
        m.put("dominantWeather", r.getDominantWeather());
        m.put("avgTemperature", r.getAvgTemperature());
        m.put("avgHumidity", r.getAvgHumidity());
        m.put("avgWindSpeed", r.getAvgWindSpeed());
        m.put("avgWindDirection", r.getAvgWindDirection());
        m.put("avgGust", r.getAvgGust());
        m.put("avgVisibility", r.getAvgVisibility());
        m.put("avgRainRate", r.getAvgRainRate());
        m.put("computedAt", r.getComputedAt());
        return m;
    }
}
