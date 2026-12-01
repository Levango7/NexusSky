package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.BadRequestException;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自动命令审批 REST 端点（2026-12-01，用户决策 1A「全部需人工确认」）。
 *
 * <pre>
 * GET  /api/v1/approvals?status=PENDING   查询申请单（默认全部状态；按租户过滤）
 * GET  /api/v1/approvals/{id}             查询单张申请单
 * POST /api/v1/approvals/{id}/approve     批准并执行（OPERATOR）
 * POST /api/v1/approvals/{id}/reject      拒绝（OPERATOR）
 * </pre>
 * <p>
 * 批准/拒绝写审计哈希链（操作人=JWT subject，IP=直连地址）；
 * 非 PENDING 申请再次决策返回 409；执行失败（飞控拒绝/无 ACK）返回 502 且
 * {@code executed=false}——不假成功。
 */
@RestController
@RequestMapping("/api/v1/approvals")
@RequireRole(Role.OBSERVER)
public class ApprovalController {

    private final ApprovalService service;
    private final JwtDecoder jwtDecoder;

    public ApprovalController(ApprovalService service, JwtDecoder jwtDecoder) {
        this.service = service;
        this.jwtDecoder = jwtDecoder;
    }

    /** 查询申请单列表。 */
    @GetMapping
    public ResponseEntity<Map<String, Object>> list(
            @RequestParam(value = "status", required = false) String status) {
        ApprovalRequest.Status filter = parseStatus(status);
        List<ApprovalRequest> requests =
                service.list(filter, TenantContext.getEffectiveTenantId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("approvals", requests);
        result.put("pending", service.pendingCount());
        return ResponseEntity.ok(result);
    }

    /** 查询单张申请单。 */
    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable("id") long id) {
        ApprovalRequest request = service.get(id, TenantContext.getEffectiveTenantId());
        if (request == null) {
            return ResponseEntity.status(404).body(Map.of("error", "approval " + id + " not found"));
        }
        return ResponseEntity.ok(approvalView(request));
    }

    /** 批准并执行。 */
    @PostMapping("/{id}/approve")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> approve(
            @PathVariable("id") long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest httpRequest) {
        String reason = str(body, "reason");
        String approver = resolveUser(httpRequest);
        ApprovalService.Outcome outcome = service.approve(
                id, approver, reason, httpRequest.getRemoteAddr(),
                TenantContext.getEffectiveTenantId());
        return toResponse(outcome);
    }

    /** 拒绝。 */
    @PostMapping("/{id}/reject")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> reject(
            @PathVariable("id") long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest httpRequest) {
        String reason = str(body, "reason");
        String approver = resolveUser(httpRequest);
        ApprovalService.Outcome outcome = service.reject(
                id, approver, reason, httpRequest.getRemoteAddr(),
                TenantContext.getEffectiveTenantId());
        return toResponse(outcome);
    }

    // =====================================================================
    // 辅助
    // =====================================================================

    private static ApprovalRequest.Status parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return ApprovalRequest.Status.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("unknown approval status: " + raw);
        }
    }

    private static String str(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object v = body.get(key);
        return v == null ? null : v.toString();
    }

    /** 从 Authorization: Bearer JWT 提取操作人；API Key / 未认证时降级标识。 */
    private String resolveUser(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return "api-key-client";
        }
        try {
            Jwt jwt = jwtDecoder.decode(header.substring(7));
            String subject = jwt.getSubject();
            return subject != null && !subject.isEmpty() ? subject : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static Map<String, Object> approvalView(ApprovalRequest r) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", r.getId());
        view.put("sysid", r.getSysid());
        view.put("action", r.getAction());
        view.put("source", r.getSource());
        view.put("params", r.getParams());
        view.put("tenantId", r.getTenantId());
        view.put("status", r.getStatus().name());
        view.put("createdAt", r.getCreatedAt());
        view.put("expiresAt", r.getExpiresAt());
        view.put("decidedBy", r.getDecidedBy());
        view.put("decidedAt", r.getDecidedAt());
        view.put("decisionReason", r.getDecisionReason());
        view.put("executed", r.isExecuted());
        view.put("executionError", r.getExecutionError());
        return view;
    }

    private static ResponseEntity<Map<String, Object>> toResponse(ApprovalService.Outcome outcome) {
        if (outcome.request() == null && outcome.code() == ApprovalService.Code.NOT_FOUND) {
            return ResponseEntity.status(404).body(Map.of("error", "approval not found"));
        }
        Map<String, Object> body = approvalView(outcome.request());
        return switch (outcome.code()) {
            case NOT_FOUND -> ResponseEntity.status(404)
                    .body(Map.of("error", "approval not found"));
            case CONFLICT -> ResponseEntity.status(409).body(body);
            case APPROVED_EXECUTION_FAILED -> ResponseEntity.status(502).body(body);
            default -> ResponseEntity.ok(body);
        };
    }
}
