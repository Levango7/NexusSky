package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.BadRequestException;
import io.aerofleet.cloud.security.ApiKeyContext;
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
 * POST /api/v1/approvals/{id}/approve     批准（OPERATOR；批准本身不执行命令，见下）
 * POST /api/v1/approvals/{id}/reject      拒绝（OPERATOR）
 * </pre>
 * <p>
 * 批准/拒绝写审计哈希链（操作人=JWT subject 或 apikey:&lt;id&gt;，IP=直连地址）；
 * 身份不可解析 → 401；非 PENDING/已过期再次决策返回 409。
 * 批准**不在 HTTP 线程执行命令**：ARM_START_MISSION 由无人值守编排在下一调度周期
 * 按完整生命周期消费；OBSTACLE_REPOSITION 由 {@link ApprovedCommandDispatcher}
 * 经事件（+2s 扫描兜底）异步执行。结果通过申请单的 executed/executionError 回写。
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
        Integer tenant = TenantContext.getEffectiveTenantId();
        List<ApprovalRequest> requests = service.list(filter, tenant);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("approvals", requests);
        // 按可见范围计数（不能泄露其他租户的待批数量）
        result.put("pending", service.pendingCount(tenant));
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

    /** 批准（仅标记 APPROVED；调度周期动作等下一周期，分发动作由 dispatcher 立即执行）。 */
    @PostMapping("/{id}/approve")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> approve(
            @PathVariable("id") long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest httpRequest) {
        String approver = resolveUser(httpRequest);
        if (approver == null) {
            return ResponseEntity.status(401).body(
                    Map.of("error", "cannot identify approver (no JWT subject / API key id)"));
        }
        String reason = capReason(str(body, "reason"));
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
        String approver = resolveUser(httpRequest);
        if (approver == null) {
            return ResponseEntity.status(401).body(
                    Map.of("error", "cannot identify approver (no JWT subject / API key id)"));
        }
        String reason = capReason(str(body, "reason"));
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

    /** 说明文本上限（进审计 detail，防止超长输入） */
    private static String capReason(String reason) {
        if (reason == null) {
            return null;
        }
        return reason.length() > 500 ? reason.substring(0, 500) + "..." : reason;
    }

    /**
     * 解析操作人：JWT subject 优先；API Key 认证取 keyId；两者都不可解析时返回 null
     * （调用方拒绝——审批是安全动作，不接受匿名/不可归属的操作人）。
     */
    private String resolveUser(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            try {
                Jwt jwt = jwtDecoder.decode(header.substring(7));
                String subject = jwt.getSubject();
                if (subject != null && !subject.isEmpty()) {
                    return subject;
                }
            } catch (Exception e) {
                return null; // Bearer 存在但无效：不降级成可执行身份
            }
        }
        String keyId = ApiKeyContext.getKeyId();
        if (keyId != null && !keyId.isEmpty()) {
            return "apikey:" + keyId;
        }
        return null;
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
            // 状态落库失败：内存已回滚，明确 503 让调用方重试，不假装 200
            case PERSIST_FAILED -> ResponseEntity.status(503).body(Map.of(
                    "error", "approval state could not be persisted; retry",
                    "approval", body));
            default -> ResponseEntity.ok(body);
        };
    }
}
