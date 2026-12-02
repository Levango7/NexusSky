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
 * 异步消费语义：批准只标记 APPROVED；下一次调度周期 consumeApproved 消费后由自动路径
 * 执行完整生命周期，结果经 recordAttempt 回写。覆盖：提交/去重（含参数）/上限、
 * 批准、消费、执行回写、拒绝、重复决策、过期（批准时锁内复核）、保留期、租户可见性。
 */
@DisplayName("ApprovalService 自动命令审批工作流")
class ApprovalServiceTest {

    private ApprovalService service;

    @BeforeEach
    void setUp() {
        service = new ApprovalService(300, 100, 3600, 604800);
    }

    private Map<String, Object> params(long dockId, long scheduleId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("dockId", dockId);
        p.put("scheduleId", scheduleId);
        return p;
    }

    /** 自动避障位置变更的目标参数（分发动作）。 */
    private Map<String, Object> target(double lat, double lon, double alt) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("lat", lat);
        p.put("lon", lon);
        p.put("alt", alt);
        p.put("directionDeg", 180.0);
        p.put("distanceM", 5.0);
        return p;
    }

    @Test
    @DisplayName("提交：生成 PENDING 申请单（动作/来源/参数/租户/TTL 完整）")
    void submitCreatesPending() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION",
                "unattended-schedule", params(1L, 5L), 7);
        assertThat(request).isNotNull();
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(request.getSysid()).isEqualTo(9);
        assertThat(request.getAction()).isEqualTo("ARM_START_MISSION");
        assertThat(request.getTenantId()).isEqualTo(7);
        assertThat(request.getParams()).containsEntry("scheduleId", 5L);
        assertThat(request.getExpiresAt()).isGreaterThan(request.getCreatedAt());
        assertThat(service.pendingCount(null)).isEqualTo(1);
    }

    @Test
    @DisplayName("提交：同键同参数去重；参数（dock/schedule）不同 → 不同申请单")
    void submitDeduplicatesByFullKey() {
        ApprovalRequest first = service.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        ApprovalRequest same = service.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        ApprovalRequest otherSchedule = service.submit(9, "ARM_START_MISSION", "s", params(1L, 6L), 7);

        assertThat(same.getId()).isEqualTo(first.getId());
        assertThat(otherSchedule.getId()).isNotEqualTo(first.getId());
        assertThat(service.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("提交：不支持的动作返回 null（不允许审批不可执行动作）")
    void submitRejectsUnsupportedAction() {
        assertThat(service.submit(9, "DO_REPOSITION", "s", params(1L, 5L), 7)).isNull();
    }

    @Test
    @DisplayName("提交：PENDING 达上限后拒绝（fail-closed）")
    void submitRespectsMaxPending() {
        ApprovalService capped = new ApprovalService(300, 1, 3600, 604800);
        assertThat(capped.submit(1, "ARM_START_MISSION", "a", params(1L, 1L), 7)).isNotNull();
        assertThat(capped.submit(2, "ARM_START_MISSION", "b", params(1L, 2L), 7)).isNull();
    }

    @Test
    @DisplayName("批准：仅标记 APPROVED（不在批准线程执行），executed=false")
    void approveOnlyMarksApproved() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);

        ApprovalService.Outcome outcome =
                service.approve(request.getId(), "alice", "ok", "10.0.0.1", 7);

        assertThat(outcome.code()).isEqualTo(ApprovalService.Code.APPROVED);
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(request.isExecuted()).isFalse();
        assertThat(request.getDecidedBy()).isEqualTo("alice");
    }

    @Test
    @DisplayName("消费：APPROVED 且未执行、同键同参数才返回")
    void consumeApprovedMatchesKey() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        assertThat(service.consumeApproved(9, "ARM_START_MISSION", "s", params(1L, 5L), 7))
                .isNull(); // 尚未批准

        service.approve(request.getId(), "alice", "", "", 7);
        assertThat(service.consumeApproved(9, "ARM_START_MISSION", "s", params(1L, 5L), 7))
                .isSameAs(request);
        // 不同参数/来源/租户不消费
        assertThat(service.consumeApproved(9, "ARM_START_MISSION", "s", params(1L, 6L), 7))
                .isNull();
        assertThat(service.consumeApproved(9, "ARM_START_MISSION", "other", params(1L, 5L), 7))
                .isNull();
        assertThat(service.consumeApproved(9, "ARM_START_MISSION", "s", params(1L, 5L), 8))
                .isNull();
    }

    @Test
    @DisplayName("执行回写：成功 executed=true；失败 → FAILED + executionError（需重新批准）")
    void recordAttemptIsHonest() {
        ApprovalRequest ok = service.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        service.approve(ok.getId(), "alice", "", "", 7);
        service.recordAttempt(ok.getId(), true, "accepted");
        assertThat(ok.isExecuted()).isTrue();
        assertThat(ok.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(ok.getSettledAt()).isPositive(); // 结算时刻（冷却窗口依据）
        // 已执行 → 不再被消费
        assertThat(service.consumeApproved(9, "ARM_START_MISSION", "s", params(1L, 5L), 7))
                .isNull();

        ApprovalRequest failed = service.submit(10, "ARM_START_MISSION", "s", params(1L, 6L), 7);
        service.approve(failed.getId(), "alice", "", "", 7);
        service.recordAttempt(failed.getId(), false, "mission upload failed");
        assertThat(failed.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(failed.getExecutionError()).contains("mission upload failed");
    }

    @Test
    @DisplayName("拒绝：状态 REJECTED，不可消费")
    void rejectBlocksConsume() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        ApprovalService.Outcome outcome = service.reject(request.getId(), "bob", "unsafe", "", 7);
        assertThat(outcome.code()).isEqualTo(ApprovalService.Code.REJECTED);
        assertThat(service.consumeApproved(9, "ARM_START_MISSION", "s", params(1L, 5L), 7))
                .isNull();
    }

    @Test
    @DisplayName("幂等：已批准/已拒绝的申请单再次决策 → CONFLICT")
    void secondDecisionConflicts() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        assertThat(service.approve(request.getId(), "alice", "", "", 7).code())
                .isEqualTo(ApprovalService.Code.APPROVED);
        assertThat(service.approve(request.getId(), "alice", "", "", 7).code())
                .isEqualTo(ApprovalService.Code.CONFLICT);
        assertThat(service.reject(request.getId(), "bob", "", "", 7).code())
                .isEqualTo(ApprovalService.Code.CONFLICT);
    }

    @Test
    @DisplayName("过期：批准时锁内复核 TTL（扫描间隔内过期单不能批）→ EXPIRED + CONFLICT")
    void approveRechecksExpiry() throws InterruptedException {
        ApprovalService shortTtl = new ApprovalService(1, 100, 3600, 604800);
        ApprovalRequest request = shortTtl.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        Thread.sleep(1100);

        ApprovalService.Outcome outcome =
                shortTtl.approve(request.getId(), "alice", "", "", 7);

        assertThat(outcome.code()).isEqualTo(ApprovalService.Code.CONFLICT);
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.EXPIRED);
    }

    @Test
    @DisplayName("过期扫描：PENDING 超时 → EXPIRED")
    void expirePending() throws InterruptedException {
        ApprovalService shortTtl = new ApprovalService(1, 100, 3600, 604800);
        ApprovalRequest request = shortTtl.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        Thread.sleep(1100);
        shortTtl.expirePending();
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.EXPIRED);
    }

    @Test
    @DisplayName("保留期：终态申请单超期清理，requests 保持有界")
    void purgesTerminalBeyondRetention() throws InterruptedException {
        ApprovalService shortRetention = new ApprovalService(300, 100, 1, 604800);
        ApprovalRequest request = shortRetention.submit(9, "ARM_START_MISSION", "s",
                params(1L, 5L), 7);
        shortRetention.reject(request.getId(), "bob", "no", "", 7);
        assertThat(shortRetention.size()).isEqualTo(1);

        Thread.sleep(1100);
        shortRetention.expirePending();

        assertThat(shortRetention.size()).isZero();
    }

    @Test
    @DisplayName("批准窗口：APPROVED 未消费超期 → EXPIRED（长 cron 间隔不会静默丢失）")
    void approvedExpiresIfNotConsumed() throws InterruptedException {
        ApprovalService shortApproved = new ApprovalService(1, 100, 3600, 1);
        ApprovalRequest request = shortApproved.submit(9, "ARM_START_MISSION", "s",
                params(1L, 5L), 7);
        shortApproved.approve(request.getId(), "alice", "", "", 7);
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);

        Thread.sleep(1100);
        shortApproved.expirePending();

        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.EXPIRED);
        assertThat(shortApproved.consumeApproved(9, "ARM_START_MISSION", "s",
                params(1L, 5L), 7)).isNull();
    }

    @Test
    @DisplayName("保留期：APPROVED 未消费不被 1h 保留期清掉（等调度周期）")
    void approvedNotPurgedByRetention() throws InterruptedException {
        ApprovalService shortRetention = new ApprovalService(300, 100, 1, 604800);
        ApprovalRequest request = shortRetention.submit(9, "ARM_START_MISSION", "s",
                params(1L, 5L), 7);
        shortRetention.approve(request.getId(), "alice", "", "", 7);

        Thread.sleep(1100);
        shortRetention.expirePending();

        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(shortRetention.consumeApproved(9, "ARM_START_MISSION", "s",
                params(1L, 5L), 7)).isSameAs(request);
    }

    @Test
    @DisplayName("租户：列表/查询/待批计数按有效租户过滤；未归属仅全局管理员可见")
    void tenantVisibility() {
        ApprovalRequest tenant7 = service.submit(1, "ARM_START_MISSION", "a", params(1L, 1L), 7);
        ApprovalRequest tenant8 = service.submit(2, "ARM_START_MISSION", "b", params(1L, 2L), 8);
        ApprovalRequest unassigned = service.submit(3, "ARM_START_MISSION", "c", params(1L, 3L), null);

        assertThat(ids(service.list(null, null)))
                .containsExactly(tenant7.getId(), tenant8.getId(), unassigned.getId());
        assertThat(ids(service.list(null, 7))).containsExactly(tenant7.getId());
        assertThat(ids(service.list(null, 8))).containsExactly(tenant8.getId());
        assertThat(ids(service.list(null, TenantContext.NO_ACCESS))).isEmpty();
        assertThat(service.pendingCount(7)).isEqualTo(1);
        assertThat(service.pendingCount(null)).isEqualTo(3);
        assertThat(service.pendingCount(TenantContext.NO_ACCESS)).isZero();
        assertThat(service.get(tenant8.getId(), 7)).isNull();
        assertThat(service.get(tenant7.getId(), 7)).isNotNull();
    }

    @Test
    @DisplayName("分发动作：OBSTACLE_REPOSITION 纳入审批管理；ARM_START_MISSION 不走分发")
    void obstacleRepositionIsManagedAndDispatched() {
        ApprovalRequest request = service.submit(9, "OBSTACLE_REPOSITION",
                "obstacle-avoidance", target(45.0, -73.0, 50.0), 7);
        assertThat(request).isNotNull();
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(service.supports("OBSTACLE_REPOSITION")).isTrue();
        assertThat(service.isDispatched("OBSTACLE_REPOSITION")).isTrue();
        assertThat(service.isDispatched("ARM_START_MISSION")).isFalse();
    }

    @Test
    @DisplayName("分发动作：FLEET_REPOSITION / FORMATION_REPOSITION 纳入审批管理（PR3b-3）")
    void fleetAndFormationActionsManaged() {
        assertThat(service.supports("FLEET_REPOSITION")).isTrue();
        assertThat(service.supports("FORMATION_REPOSITION")).isTrue();
        assertThat(service.isDispatched("FLEET_REPOSITION")).isTrue();
        assertThat(service.isDispatched("FORMATION_REPOSITION")).isTrue();
    }

    @Test
    @DisplayName("分发作用域：不同 missionRef/formationId 的同机申请不互相复用/作废")
    void dispatchedScopeSeparatesRequests() {
        Map<String, Object> fleetA = target(45.0, -73.0, 50.0);
        fleetA.put("missionRef", "orch-plan:1");
        Map<String, Object> fleetB = target(45.0, -73.0, 50.0);
        fleetB.put("missionRef", "orch-plan:2");
        ApprovalRequest a = service.submit(9, "FLEET_REPOSITION",
                "emergency-orchestrator", fleetA, 7);
        ApprovalRequest b = service.submit(9, "FLEET_REPOSITION",
                "emergency-orchestrator", fleetB, 7);
        assertThat(b.getId()).isNotEqualTo(a.getId());
        assertThat(a.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(service.size()).isEqualTo(2);

        Map<String, Object> formation1 = target(45.0, -73.0, 50.0);
        formation1.put("formationId", 1);
        Map<String, Object> formation2 = target(45.0, -73.0, 50.0);
        formation2.put("formationId", 2);
        ApprovalRequest c = service.submit(10, "FORMATION_REPOSITION",
                "formation-keeper", formation1, 7);
        ApprovalRequest d = service.submit(10, "FORMATION_REPOSITION",
                "formation-keeper", formation2, 7);
        assertThat(d.getId()).isNotEqualTo(c.getId());
    }

    @Test
    @DisplayName("按作用域撤回：只撤 PENDING；APPROVED/其它作用域不动（PR4 abort 联动）")
    void cancelPendingByScopeOnlyPending() {
        Map<String, Object> plan1 = target(45.0, -73.0, 50.0);
        plan1.put("missionRef", "orch-plan:1");
        Map<String, Object> plan2 = target(45.0, -73.0, 50.0);
        plan2.put("missionRef", "orch-plan:2");
        ApprovalRequest pending = service.submit(9, "FLEET_REPOSITION",
                "emergency-orchestrator", plan1, 7);
        ApprovalRequest approved = service.submit(9, "FLEET_REPOSITION",
                "emergency-orchestrator", plan2, 7);
        service.approve(approved.getId(), "alice", "", "", 7);

        int cancelled = service.cancelPendingByScope("orch-plan:1", "plan aborted");

        assertThat(cancelled).isEqualTo(1);
        assertThat(pending.getStatus()).isEqualTo(ApprovalRequest.Status.EXPIRED);
        assertThat(pending.getDecisionReason()).contains("plan aborted");
        assertThat(approved.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
    }

    @Test
    @DisplayName("分发去重：同键目标 ≤10m 复用同一 PENDING（坐标微变不刷屏）")
    void obstacleRepositionDeduplicatesWithinTolerance() {
        ApprovalRequest first = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0, -73.0, 50.0), 7);
        // 纬度 +0.000005° ≈ 0.56m
        ApprovalRequest near = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.000005, -73.0, 50.0), 7);
        assertThat(near.getId()).isEqualTo(first.getId());
        assertThat(service.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("分发作废：同键目标移动 >10m → 旧 PENDING EXPIRED(superseded)，按新目标新建")
    void obstacleRepositionSupersedesWhenTargetMoves() {
        ApprovalRequest first = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0, -73.0, 50.0), 7);
        // 纬度 +0.0002° ≈ 22m
        ApprovalRequest moved = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0002, -73.0, 50.0), 7);
        assertThat(moved.getId()).isNotEqualTo(first.getId());
        assertThat(first.getStatus()).isEqualTo(ApprovalRequest.Status.EXPIRED);
        assertThat(first.getDecisionReason()).contains("superseded");
        assertThat(moved.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(service.pendingCount(null)).isEqualTo(1);
    }

    @Test
    @DisplayName("分发：已批准未执行的旧目标优先执行，不被新目标静默替换")
    void approvedObstacleRequestIsNotSuperseded() {
        ApprovalRequest first = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0, -73.0, 50.0), 7);
        service.approve(first.getId(), "alice", "", "", 7);
        ApprovalRequest moved = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0002, -73.0, 50.0), 7);
        assertThat(moved.getId()).isEqualTo(first.getId());
        assertThat(first.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(service.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("认领：只认领分发动作的 APPROVED 单，且租约内不可重复认领")
    void claimOnlyDispatchedApprovedWithLease() {
        ApprovalRequest arm = service.submit(9, "ARM_START_MISSION", "s", params(1L, 5L), 7);
        service.approve(arm.getId(), "alice", "", "", 7);
        assertThat(service.claimForExecution(arm.getId())).isNull(); // 非分发动作

        ApprovalRequest request = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0, -73.0, 50.0), 7);
        assertThat(service.claimForExecution(request.getId())).isNull(); // 未批准
        service.approve(request.getId(), "alice", "", "", 7);
        assertThat(service.claimForExecution(request.getId())).isSameAs(request);
        assertThat(service.claimForExecution(request.getId())).isNull(); // 租约未释放
        service.claimLeaseMs = 0; // 模拟执行者崩溃后租约过期
        assertThat(service.claimForExecution(request.getId())).isSameAs(request);
    }

    @Test
    @DisplayName("批准窗口：分发动作批准后短窗口内未执行 → EXPIRED，认领拒绝")
    void obstacleApprovalWindowExpires() throws InterruptedException {
        service.obstacleApprovedWindowSeconds = 1;
        ApprovalRequest request = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0, -73.0, 50.0), 7);
        service.approve(request.getId(), "alice", "", "", 7);
        Thread.sleep(1100);
        assertThat(service.claimForExecution(request.getId())).isNull();
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.EXPIRED);
        assertThat(request.getSettledAt()).isPositive();
    }

    @Test
    @DisplayName("冷却：分发动作结算后 30s 内拒绝新申请（执行后障碍报告不刷屏）")
    void obstacleRepositionCooldownAfterSettlement() {
        ApprovalRequest request = service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0, -73.0, 50.0), 7);
        service.approve(request.getId(), "alice", "", "", 7);
        service.recordAttempt(request.getId(), true, "executed");
        assertThat(request.getSettledAt()).isPositive();

        assertThat(service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0, -73.0, 50.0), 7)).isNull();
        service.obstacleCooldownSeconds = 0;
        assertThat(service.submit(9, "OBSTACLE_REPOSITION", "o",
                target(45.0, -73.0, 50.0), 7)).isNotNull();
    }

    private static List<Long> ids(List<ApprovalRequest> requests) {
        List<Long> out = new ArrayList<>();
        for (ApprovalRequest r : requests) {
            out.add(r.getId());
        }
        return out;
    }
}
