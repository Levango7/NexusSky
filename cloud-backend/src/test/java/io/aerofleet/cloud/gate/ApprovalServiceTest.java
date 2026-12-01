package io.aerofleet.cloud.gate;

import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ApprovalService 审批工作流单测（2026-12-01，用户决策 1A：全部需人工确认）。
 * <p>
 * 覆盖：提交/去重/上限、批准执行、执行失败不假成功、拒绝、重复决策冲突、
 * 过期、租户可见性。执行器用子类桩（记录调用），不依赖 Mockito。
 */
@DisplayName("ApprovalService 自动命令审批工作流")
class ApprovalServiceTest {

    /** 桩执行器：记录调用次数，可配置抛错。 */
    private static final class FakeExecutor extends ApprovedCommandExecutor {
        int calls;
        boolean fail;
        ApprovalRequest last;

        FakeExecutor() {
            super(null);
        }

        @Override
        public boolean supports(String action) {
            return "ARM_START_MISSION".equals(action);
        }

        @Override
        public String execute(ApprovalRequest request) {
            calls++;
            last = request;
            if (fail) {
                throw new IllegalStateException("drone rejected");
            }
            return "accepted";
        }
    }

    private FakeExecutor executor;
    private ApprovalService service;

    @BeforeEach
    void setUp() {
        executor = new FakeExecutor();
        service = new ApprovalService(executor, 300, 100, 3600);
    }

    private Map<String, Object> params() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("dockId", 1L);
        return p;
    }

    @Test
    @DisplayName("提交：生成 PENDING 申请单（动作/来源/租户/TTL 完整）")
    void submitCreatesPending() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION",
                "unattended-schedule", params(), 7);
        assertThat(request).isNotNull();
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(request.getSysid()).isEqualTo(9);
        assertThat(request.getAction()).isEqualTo("ARM_START_MISSION");
        assertThat(request.getTenantId()).isEqualTo(7);
        assertThat(request.getExpiresAt()).isGreaterThan(request.getCreatedAt());
        assertThat(service.pendingCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("提交：同目标+动作+来源+租户 去重复用同一张申请单")
    void submitDeduplicates() {
        ApprovalRequest first = service.submit(9, "ARM_START_MISSION", "s", params(), 7);
        ApprovalRequest second = service.submit(9, "ARM_START_MISSION", "s", params(), 7);
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(service.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("提交：不支持的动作返回 null（不允许审批不可执行命令）")
    void submitRejectsUnsupportedAction() {
        assertThat(service.submit(9, "DO_REPOSITION", "s", params(), 7)).isNull();
    }

    @Test
    @DisplayName("提交：PENDING 达上限后拒绝（fail-closed）")
    void submitRespectsMaxPending() {
        ApprovalService capped = new ApprovalService(executor, 300, 1, 3600);
        assertThat(capped.submit(1, "ARM_START_MISSION", "a", params(), 7)).isNotNull();
        assertThat(capped.submit(2, "ARM_START_MISSION", "b", params(), 7)).isNull();
    }

    @Test
    @DisplayName("批准：执行器被调用，状态 APPROVED + executed")
    void approveExecutes() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", params(), 7);

        ApprovalService.Outcome outcome =
                service.approve(request.getId(), "alice", "ok", "10.0.0.1", 7);

        assertThat(outcome.code()).isEqualTo(ApprovalService.Code.APPROVED_EXECUTED);
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(request.isExecuted()).isTrue();
        assertThat(request.getDecidedBy()).isEqualTo("alice");
        assertThat(executor.calls).isEqualTo(1);
        assertThat(executor.last).isSameAs(request);
    }

    @Test
    @DisplayName("批准：执行失败 → FAILED + executionError（不假成功）")
    void approveExecutionFailureIsHonest() {
        executor.fail = true;
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", params(), 7);

        ApprovalService.Outcome outcome = service.approve(request.getId(), "alice", "", "", 7);

        assertThat(outcome.code()).isEqualTo(ApprovalService.Code.APPROVED_EXECUTION_FAILED);
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.isExecuted()).isFalse();
        assertThat(request.getExecutionError()).contains("drone rejected");
    }

    @Test
    @DisplayName("拒绝：状态 REJECTED，执行器不被调用")
    void rejectDoesNotExecute() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", params(), 7);

        ApprovalService.Outcome outcome = service.reject(request.getId(), "bob", "unsafe", "", 7);

        assertThat(outcome.code()).isEqualTo(ApprovalService.Code.REJECTED);
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.REJECTED);
        assertThat(executor.calls).isZero();
    }

    @Test
    @DisplayName("幂等：已批准/已拒绝的申请单再次决策 → CONFLICT")
    void secondDecisionConflicts() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", params(), 7);
        assertThat(service.approve(request.getId(), "alice", "", "", 7).code())
                .isEqualTo(ApprovalService.Code.APPROVED_EXECUTED);

        assertThat(service.approve(request.getId(), "alice", "", "", 7).code())
                .isEqualTo(ApprovalService.Code.CONFLICT);
        assertThat(service.reject(request.getId(), "bob", "", "", 7).code())
                .isEqualTo(ApprovalService.Code.CONFLICT);
    }

    @Test
    @DisplayName("过期：TTL 到期的 PENDING 自动 EXPIRED，不能再批")
    void expirePending() throws InterruptedException {
        ApprovalService shortTtl = new ApprovalService(executor, 1, 100, 3600);
        ApprovalRequest request = shortTtl.submit(9, "ARM_START_MISSION", "s", params(), 7);
        Thread.sleep(1100);

        shortTtl.expirePending();

        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.EXPIRED);
        assertThat(shortTtl.approve(request.getId(), "alice", "", "", 7).code())
                .isEqualTo(ApprovalService.Code.CONFLICT);
        assertThat(executor.calls).isZero();
    }

    @Test
    @DisplayName("保留期：终态申请单超期清理，requests 保持有界")
    void purgesTerminalBeyondRetention() throws InterruptedException {
        ApprovalService shortRetention = new ApprovalService(executor, 300, 100, 1);
        ApprovalRequest request = shortRetention.submit(9, "ARM_START_MISSION", "s", params(), 7);
        shortRetention.reject(request.getId(), "bob", "no", "", 7);
        assertThat(shortRetention.size()).isEqualTo(1);

        Thread.sleep(1100);
        shortRetention.expirePending();

        assertThat(shortRetention.size()).isZero();
    }

    @Test
    @DisplayName("租户：列表/查询按有效租户过滤；未归属仅全局管理员可见")
    void tenantVisibility() {
        ApprovalRequest tenant7 = service.submit(1, "ARM_START_MISSION", "a", params(), 7);
        ApprovalRequest tenant8 = service.submit(2, "ARM_START_MISSION", "b", params(), 8);
        ApprovalRequest unassigned = service.submit(3, "ARM_START_MISSION", "c", params(), null);

        assertThat(ids(service.list(null, null)))
                .containsExactly(tenant7.getId(), tenant8.getId(), unassigned.getId());
        assertThat(ids(service.list(null, 7))).containsExactly(tenant7.getId());
        assertThat(ids(service.list(null, 8))).containsExactly(tenant8.getId());
        assertThat(ids(service.list(null, TenantContext.NO_ACCESS))).isEmpty();
        assertThat(service.get(tenant8.getId(), 7)).isNull();
        assertThat(service.get(tenant7.getId(), 7)).isNotNull();
    }

    private static List<Long> ids(List<ApprovalRequest> requests) {
        List<Long> out = new ArrayList<>();
        for (ApprovalRequest r : requests) {
            out.add(r.getId());
        }
        return out;
    }
}
