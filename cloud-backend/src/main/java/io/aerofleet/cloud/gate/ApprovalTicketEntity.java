package io.aerofleet.cloud.gate;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自动命令审批申请单持久化实体（V45）。
 *
 * <p>域对象保持纯 POJO（无 JPA 注解）；本实体只做落库映射，两个方向的转换
 * 集中在 {@link #fromRequest(ApprovalRequest)} / {@link #toRequest()}。
 * params 以 JSON 文本存事件快照（与 V30/V31 同一纪律）。
 */
@Entity
@Table(name = "approval_tickets")
public class ApprovalTicketEntity {

    private static final Logger log = LoggerFactory.getLogger(ApprovalTicketEntity.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Id
    @Column(name = "id", nullable = false)
    private Long id;

    @Column(name = "sysid", nullable = false)
    private Integer sysid;

    @Column(name = "action", nullable = false, length = 64)
    private String action;

    @Column(name = "source", length = 128)
    private String source;

    @Column(name = "params_json", nullable = false)
    private String paramsJson;

    @Column(name = "tenant_id")
    private Integer tenantId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ApprovalRequest.Status status;

    @Column(name = "decided_by", length = 128)
    private String decidedBy;

    @Column(name = "decided_at")
    private Long decidedAt;

    @Column(name = "decision_reason")
    private String decisionReason;

    @Column(name = "executed", nullable = false)
    private Boolean executed;

    @Column(name = "execution_error")
    private String executionError;

    @Column(name = "claimed_by", length = 128)
    private String claimedBy;

    @Column(name = "claimed_at")
    private Long claimedAt;

    @Column(name = "settled_at")
    private Long settledAt;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "expires_at", nullable = false)
    private Long expiresAt;

    protected ApprovalTicketEntity() {
        // JPA 用
    }

    public static ApprovalTicketEntity fromRequest(ApprovalRequest r) {
        ApprovalTicketEntity e = new ApprovalTicketEntity();
        e.id = r.getId();
        e.sysid = r.getSysid();
        e.action = r.getAction();
        e.source = r.getSource();
        e.tenantId = r.getTenantId();
        e.status = r.getStatus();
        e.decidedBy = r.getDecidedBy();
        e.decidedAt = r.getDecidedAt() > 0 ? r.getDecidedAt() : null;
        e.decisionReason = r.getDecisionReason();
        e.executed = r.isExecuted();
        e.executionError = r.getExecutionError();
        e.claimedBy = r.getClaimedBy();
        e.claimedAt = r.getClaimedAt() > 0 ? r.getClaimedAt() : null;
        e.settledAt = r.getSettledAt() > 0 ? r.getSettledAt() : null;
        e.createdAt = r.getCreatedAt();
        e.expiresAt = r.getExpiresAt();
        try {
            e.paramsJson = MAPPER.writeValueAsString(r.getParams());
        } catch (Exception ex) {
            log.warn("审批参数序列化失败 approval={}，按空 Map 落库：{}", r.getId(), ex.getMessage());
            e.paramsJson = "{}";
        }
        return e;
    }

    public ApprovalRequest toRequest() {
        Map<String, Object> params = new LinkedHashMap<>();
        try {
            Map<String, Object> parsed = paramsJson == null || paramsJson.isBlank()
                    ? null
                    : MAPPER.readValue(paramsJson, new TypeReference<>() {});
            if (parsed != null) {
                params.putAll(parsed);
            }
        } catch (Exception ex) {
            log.warn("审批参数反序列化失败 approval={}，按空 Map 重建：{}", id, ex.getMessage());
        }
        ApprovalRequest r = new ApprovalRequest(id, sysid, action, source, params,
                tenantId, createdAt, expiresAt);
        r.setStatus(status);
        r.setDecidedBy(decidedBy);
        if (decidedAt != null) {
            r.setDecidedAt(decidedAt);
        }
        r.setDecisionReason(decisionReason);
        r.setExecuted(executed != null && executed);
        r.setExecutionError(executionError);
        r.setClaimedBy(claimedBy);
        if (claimedAt != null) {
            r.setClaimedAt(claimedAt);
        }
        if (settledAt != null) {
            r.setSettledAt(settledAt);
        }
        return r;
    }

    public Long getId() {
        return id;
    }

    public int getSysid() {
        return sysid;
    }

    public String getAction() {
        return action;
    }

    public Integer getTenantId() {
        return tenantId;
    }

    public ApprovalRequest.Status getStatus() {
        return status;
    }

    public boolean getExecuted() {
        return executed != null && executed;
    }
}
