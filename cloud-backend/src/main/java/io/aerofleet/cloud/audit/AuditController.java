package io.aerofleet.cloud.audit;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.ForbiddenException;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审计日志查询端点。
 * <p>
 * GET /api/v1/audit/logs — 查询审计日志（仅 {@link Role#ADMIN}）。
 * GET /api/v1/audit/verify — 校验审计哈希链完整性（仅 {@link Role#ADMIN}）。
 * <p>
 * 支持参数：
 * <ul>
 *   <li>{@code limit} — 返回最近 N 条，缺省 {@value #DEFAULT_LIMIT}、上限 {@value #MAX_LIMIT}</li>
 * </ul>
 * <p>
 * <b>没有"默认全部"</b>：{@code aerofleet.audit.persist-to-db=true}（合规部署的必要姿态）时，
 * {@code findAll()} 走的是 {@code findAllByOrderByIdDesc()} —— <b>整张 audit_log 表</b>；
 * 而该表是只增表（每个写请求一行），且 {@code aerofleet.audit.retention-days} 默认为 0（永不删除）。
 * 旧实现缺省即走 {@code findAll()}：单机演示（内存模式，上限 1000 条）看不出来，
 * 一旦落库跑上几个月，一次不带 limit 的查询就能把堆打满。
 * 口径与 {@link io.aerofleet.cloud.api.controller.FlightLogController} 一致（缺省 200、上限 5000），
 * 但本端点不提供"取全部"的入口。
 * <p>
 * <b>租户作用域（V52）</b>：全局管理员（{@link TenantContext#isGlobalScope()}）可见全平台；
 * 租户 ADMIN 只读 {@code tenant_id} 等于本租户的行；无租户作用域（NO_ACCESS）直接 403。
 * 历史行（{@code tenant_id} 为 null，加列前采集）不会出现在任何租户视图中，仅全局管理员可见。
 * 哈希链校验 {@code /verify} 仍只允许全局管理员（链跨租户、无法按租户切段）。
 * <p>
 * RBAC 通过 {@link RequireRole} 注解声明，当 {@code aerofleet.security.rbac-enabled=true}
 * 且非 dev-mode 时由 {@link io.aerofleet.cloud.security.RoleInterceptor} 拦截校验。
 */
@RestController
@RequestMapping("/api/v1/audit")
public class AuditController {

    /** 未传 {@code limit} 时的返回条数。 */
    static final int DEFAULT_LIMIT = 200;

    /** 单次查询最多返回的条数（防止一次请求把整表读进堆）。 */
    static final int MAX_LIMIT = 5000;

    private final AuditService auditService;

    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    /**
     * 查询审计日志。
     * <p>
     * GET /api/v1/audit/logs?limit=100
     *
     * @param limit 最大返回条数（可选；缺省 {@value #DEFAULT_LIMIT}，上限 {@value #MAX_LIMIT}，
     *              非正数按 1 处理）。<b>不会</b>返回全表。
     * @return 审计日志列表（最新在前）
     */
    @GetMapping("/logs")
    @RequireRole(Role.ADMIN)
    public ResponseEntity<List<Map<String, Object>>> getLogs(
            @RequestParam(value = "limit", required = false) Integer limit) {
        int n = boundedLimit(limit);
        List<AuditLog> logs;
        if (TenantContext.isGlobalScope()) {
            // 全局管理员（含全局 API Key）可见全平台
            logs = auditService.findRecent(n);
        } else if (TenantContext.isNoAccess()) {
            throw new ForbiddenException("audit log requires an authenticated tenant scope");
        } else {
            // 租户 ADMIN 只读本租户（V52 tenant_id 下推，见 AuditService.findRecentForTenant）
            logs = auditService.findRecentForTenant(TenantContext.getEffectiveTenantId(), n);
        }

        List<Map<String, Object>> result = logs.stream()
                .map(this::toJson)
                .toList();

        return ResponseEntity.ok(result);
    }

    /**
     * 把外部传入的 {@code limit} 收口到 [1, {@value #MAX_LIMIT}]；缺省取 {@value #DEFAULT_LIMIT}。
     * <p>
     * 不保留"0 或负数 = 全部"的旧语义：那正是把整表读进堆的入口，且调用方从参数上看不出
     * 自己在请求全量。
     */
    static int boundedLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        return Math.max(1, Math.min(MAX_LIMIT, limit));
    }

    /**
     * 校验审计日志哈希链完整性。
     * <p>
     * GET /api/v1/audit/verify
     *
     * @return 校验结果（ok / checked / brokenAtId / reason / truncated）；
     *         {@code truncated=true} 表示链首之前还有已不存在的记录（审计保留删除了前缀，
     *         或纯内存模式下容量裁剪），此时 {@code ok} 只描述现存链段
     */
    @GetMapping("/verify")
    @RequireRole(Role.ADMIN)
    public ResponseEntity<Map<String, Object>> verify() {
        requireGlobalScope();
        AuditService.ChainVerification v = auditService.verifyChain();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", v.ok());
        body.put("checked", v.checked());
        body.put("brokenAtId", v.brokenAtId());
        body.put("reason", v.reason());
        body.put("truncated", v.truncated());
        return ResponseEntity.ok(body);
    }

    /**
     * audit_log 当前没有 tenant_id 列，无法按租户做行级过滤。为了让租户 ADMIN 不能借
     * ADMIN 角色读取全平台审计（账号/IP/操作），在表结构支持租户归属之前只允许全局管理员
     * （无租户上下文）访问；租户管理员 fail-closed 403，不返回任何日志或链信息。
     */
    private void requireGlobalScope() {
        if (!TenantContext.isGlobalScope()) {
            throw new ForbiddenException("global ADMIN required: audit log is not tenant-scoped");
        }
    }

    /**
     * 将 {@link AuditLog} 序列化为 JSON 友好的 Map 结构。
     * <p>
     * 含 detail 与哈希链指针（prevHash/entryHash），便于审计侧导出后复核。
     */
    private Map<String, Object> toJson(AuditLog log) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("timestamp", log.getTimestamp().toString());
        m.put("userId", log.getUserId());
        m.put("action", log.getAction());
        m.put("target", log.getTarget());
        m.put("detail", log.getDetail() != null ? log.getDetail() : "");
        m.put("ip", log.getIp() != null ? log.getIp() : "");
        m.put("tenantId", log.getTenantId());
        m.put("prevHash", log.getPrevHash());
        m.put("entryHash", log.getEntryHash());
        return m;
    }
}
