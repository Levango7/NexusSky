package io.aerofleet.cloud.commadapt;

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
 * 连接质量历史台账 REST（计费第 4 刀）：按租户读取持久化
 * 的连接质量日快照。
 *
 * <pre>
 * GET /api/v1/link-quality  查询本租户连接质量历史（全局管理员返回全部租户）
 * </pre>
 *
 * <p>读权限 OBSERVER；按租户过滤（{@code TenantContext} 为 null
 * 的全局管理员返回全部租户快照）。
 */
@RestController
@RequestMapping("/api/v1/link-quality")
@RequireRole(Role.OBSERVER)
public class LinkQualityLedgerController {

    private final LinkQualityLedgerService service;

    public LinkQualityLedgerController(LinkQualityLedgerService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list() {
        Integer tenant = TenantContext.getEffectiveTenantId();
        List<LinkQualityLedgerEntity> rows = service.historyOf(tenant);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenant);
        out.put("linkQuality", rows.stream()
                .map(LinkQualityLedgerController::view).toList());
        return ResponseEntity.ok(out);
    }

    private static Map<String, Object> view(LinkQualityLedgerEntity r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenantId", r.getTenantId());
        m.put("periodDay", r.getPeriodDay().toString());
        m.put("sampleCount", r.getSampleCount());
        m.put("avgScore", r.getAvgScore());
        m.put("avgRssiDbm", r.getAvgRssiDbm());
        m.put("avgLatencyMs", r.getAvgLatencyMs());
        m.put("avgPacketLossPct", r.getAvgPacketLossPct());
        m.put("avgJitterMs", r.getAvgJitterMs());
        m.put("avgBandwidthKbps", r.getAvgBandwidthKbps());
        m.put("gradeA", r.getGradeA());
        m.put("gradeB", r.getGradeB());
        m.put("gradeC", r.getGradeC());
        m.put("gradeD", r.getGradeD());
        m.put("gradeF", r.getGradeF());
        m.put("dominantBestLink", r.getDominantBestLink());
        m.put("qualityLabel", r.getQualityLabel());
        m.put("computedAt", r.getComputedAt());
        return m;
    }
}
