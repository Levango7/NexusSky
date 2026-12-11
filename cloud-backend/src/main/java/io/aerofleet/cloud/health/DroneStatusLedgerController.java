package io.aerofleet.cloud.health;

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
 * 无人机状态历史台账 REST（计费第 5 刀）：按租户读取持久化
 * 的无人机状态日快照。
 *
 * <pre>
 * GET /api/v1/drone-status  查询本租户无人机状态历史（全局管理员返回全部租户）
 * </pre>
 *
 * <p>读权限 OBSERVER；按租户过滤（{@code TenantContext} 为 null
 * 的全局管理员返回全部租户快照）。
 */
@RestController
@RequestMapping("/api/v1/drone-status")
@RequireRole(Role.OBSERVER)
public class DroneStatusLedgerController {

    private final DroneStatusLedgerService service;

    public DroneStatusLedgerController(DroneStatusLedgerService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list() {
        Integer tenant = TenantContext.getEffectiveTenantId();
        List<DroneStatusLedgerEntity> rows = service.historyOf(tenant);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenant);
        out.put("droneStatus", rows.stream()
                .map(DroneStatusLedgerController::view).toList());
        return ResponseEntity.ok(out);
    }

    private static Map<String, Object> view(DroneStatusLedgerEntity r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantId", r.getTenantId());
        m.put("periodDay", r.getPeriodDay().toString());
        m.put("sampleCount", r.getSampleCount());
        m.put("droneCount", r.getDroneCount());
        m.put("avgScore", r.getAvgScore());
        m.put("gradeA", r.getGradeA());
        m.put("gradeB", r.getGradeB());
        m.put("gradeC", r.getGradeC());
        m.put("gradeD", r.getGradeD());
        m.put("gradeF", r.getGradeF());
        m.put("statusHealthy", r.getStatusHealthy());
        m.put("statusWarning", r.getStatusWarning());
        m.put("statusCritical", r.getStatusCritical());
        m.put("dominantGrade", r.getDominantGrade());
        m.put("statusLabel", r.getStatusLabel());
        m.put("computedAt", r.getComputedAt());
        return m;
    }
}
