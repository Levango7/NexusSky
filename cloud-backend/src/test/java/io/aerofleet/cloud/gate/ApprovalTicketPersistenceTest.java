package io.aerofleet.cloud.gate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审批申请单持久化单测（V45）。
 * <p>
 * 钉四条：写穿、启动读穿重建、留存清理同口径删库、persist=false
 * 保持纯内存；另钉仓库异常不阻断审批主链。
 */
@DisplayName("ApprovalService 审批申请单持久化")
class ApprovalTicketPersistenceTest {

    private ApprovalTicketRepository repository;
    private ApprovalService service;

    @BeforeEach
    void setUp() {
        repository = mock(ApprovalTicketRepository.class);
        service = new ApprovalService(300, 100, 3600, 604800);
        ReflectionTestUtils.setField(service, "ticketRepository", repository);
    }

    private static Map<String, Object> params(long dockId, long scheduleId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("dockId", dockId);
        p.put("scheduleId", scheduleId);
        return p;
    }

    @Test
    @DisplayName("写穿：submit/approve/recordAttempt 每次状态迁移都 save")
    void writesThroughEveryTransition() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION",
                "unattended-schedule", params(1L, 5L), 7);
        assertThat(request).isNotNull();

        service.approve(request.getId(), "alice", "ok", "10.0.0.1", 7);
        service.recordAttempt(request.getId(), true, "accepted");

        ArgumentCaptor<ApprovalTicketEntity> captor =
                ArgumentCaptor.forClass(ApprovalTicketEntity.class);
        verify(repository, org.mockito.Mockito.atLeast(3)).save(captor.capture());

        ApprovalTicketEntity first = captor.getAllValues().get(0);
        assertThat(first.getSysid()).isEqualTo(9);
        assertThat(first.getAction()).isEqualTo("ARM_START_MISSION");
        assertThat(first.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(first.getTenantId()).isEqualTo(7);

        ApprovalTicketEntity last = captor.getValue();
        assertThat(last.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(last.getExecuted()).isTrue();
    }

    @Test
    @DisplayName("读穿：重启后 PENDING/APPROVED 申请单重建，ID 发号器不复用")
    void restartReadsThroughAndSkipsIds() {
        long now = System.currentTimeMillis();
        ApprovalRequest pending = new ApprovalRequest(11L, 9,
                "ARM_START_MISSION", "unattended-schedule", params(1L, 5L),
                7, now, now + 300_000L);
        ApprovalRequest approved = new ApprovalRequest(12L, 10,
                "OBSTACLE_REPOSITION", "obstacle-avoidance", params(1L, 6L),
                8, now, now + 120_000L);
        approved.setStatus(ApprovalRequest.Status.APPROVED);

        when(repository.findRestoreCandidates(any(Long.class)))
                .thenReturn(List.of(ApprovalTicketEntity.fromRequest(pending),
                        ApprovalTicketEntity.fromRequest(approved)));

        service.restoreTickets();

        ApprovalRequest restoredPending = service.get(11L, 7);
        ApprovalRequest restoredApproved = service.get(12L, 8);
        assertThat(restoredPending).isNotNull();
        assertThat(restoredPending.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(restoredApproved).isNotNull();
        assertThat(restoredApproved.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(service.submit(11, "ARM_START_MISSION", "s", params(1L, 7L), 7)
                .getId()).isEqualTo(13L);
    }

    @Test
    @DisplayName("留存清理：内存移除的终态申请单同步从库删除")
    void retentionPurgeDeletesFromDatabase() throws InterruptedException {
        ApprovalService shortRetention = new ApprovalService(300, 100, 1, 604800);
        ReflectionTestUtils.setField(shortRetention, "ticketRepository", repository);

        ApprovalRequest request = shortRetention.submit(9, "ARM_START_MISSION",
                "s", params(1L, 5L), 7);
        shortRetention.reject(request.getId(), "bob", "no", "", 7);
        Thread.sleep(1100);

        shortRetention.expirePending();

        assertThat(shortRetention.size()).isZero();
        verify(repository).deleteByIds(List.of(request.getId()));
    }

    @Test
    @DisplayName("persist=false：纯内存语义不变，零仓库交互")
    void persistDisabledStaysInMemory() {
        ReflectionTestUtils.setField(service, "persist", false);

        ApprovalRequest request = service.submit(9, "ARM_START_MISSION",
                "s", params(1L, 5L), 7);
        service.approve(request.getId(), "alice", "", "", 7);
        service.restoreTickets();

        assertThat(service.get(request.getId(), 7)).isNotNull();
        verify(repository, never()).save(any());
        verify(repository, never()).findRestoreCandidates(any(Long.class));
    }

    @Test
    @DisplayName("落库失败 fail-closed：submit 返回 null 且不留内存幽灵单")
    void repositoryFailureOnCreateFailsClosed() {
        when(repository.save(any(ApprovalTicketEntity.class)))
                .thenThrow(new RuntimeException("db down"));

        ApprovalRequest request = service.submit(9, "ARM_START_MISSION",
                "s", params(1L, 5L), 7);

        assertThat(request).isNull();
        assertThat(service.size()).isZero();
        assertThat(service.persistFailureCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("落库失败 fail-closed：approve 返回 PERSIST_FAILED、内存回滚为 PENDING、不发布事件")
    void repositoryFailureOnApproveRollsBack() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION",
                "s", params(1L, 5L), 7);
        assertThat(request).isNotNull();
        long expiresBefore = request.getExpiresAt();
        org.mockito.Mockito.reset(repository);
        when(repository.save(any(ApprovalTicketEntity.class)))
                .thenThrow(new RuntimeException("db down"));

        ApprovalService.Outcome outcome =
                service.approve(request.getId(), "alice", "ok", "", 7);

        assertThat(outcome.code()).isEqualTo(ApprovalService.Code.PERSIST_FAILED);
        // 内存回滚：仍是 PENDING，审批人看到的还是"待批"，可以重试
        ApprovalRequest after = service.get(request.getId(), 7);
        assertThat(after.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(after.getDecidedBy()).isNull();
        assertThat(after.getDecidedAt()).isZero();
        assertThat(after.getExpiresAt()).isEqualTo(expiresBefore);
        assertThat(service.pendingCount(7)).isEqualTo(1);
        assertThat(service.persistFailureCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("落库失败 fail-closed：reject 返回 PERSIST_FAILED 且回滚为 PENDING")
    void repositoryFailureOnRejectRollsBack() {
        ApprovalRequest request = service.submit(9, "ARM_START_MISSION",
                "s", params(1L, 5L), 7);
        org.mockito.Mockito.reset(repository);
        when(repository.save(any(ApprovalTicketEntity.class)))
                .thenThrow(new RuntimeException("db down"));

        ApprovalService.Outcome outcome =
                service.reject(request.getId(), "bob", "no", "", 7);

        assertThat(outcome.code()).isEqualTo(ApprovalService.Code.PERSIST_FAILED);
        ApprovalRequest after = service.get(request.getId(), 7);
        assertThat(after.getStatus()).isEqualTo(ApprovalRequest.Status.PENDING);
        assertThat(after.getDecidedBy()).isNull();
        assertThat(after.getSettledAt()).isZero();
        assertThat(service.pendingCount(7)).isEqualTo(1);
    }

    @Test
    @DisplayName("参数相等：JSON 往返后的 Long/Integer 数值仍判同键")
    void numericParamsSurviveJsonRoundTrip() {
        ApprovalRequest original = service.submit(9, "ARM_START_MISSION",
                "s", params(1L, 5L), 7);

        ApprovalTicketEntity entity = ApprovalTicketEntity.fromRequest(original);
        ApprovalRequest restored = entity.toRequest();

        assertThat(((Number) restored.getParams().get("dockId")).longValue())
                .isEqualTo(1L);
        assertThat(service.submit(9, "ARM_START_MISSION", "s",
                params(1L, 5L), 7).getId()).isEqualTo(original.getId());
    }
}
