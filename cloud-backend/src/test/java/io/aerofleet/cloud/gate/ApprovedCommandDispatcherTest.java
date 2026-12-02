package io.aerofleet.cloud.gate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ApprovedCommandDispatcher 单测（PR3b-2/PR3b-3）。
 * <p>
 * 职责边界：分发器只做「认领租约 + 动作路由 + 参数搬运 + 结果回写」；
 * 具体执行前复核（租户/在线/armed/目标/GUIDED/围栏）由 {@link RepositionExecutor}
 * 承担（其单测见 {@code RepositionExecutorTest}）。本类钉住：
 * 分发动作白名单（避障/机队/编队，永不含 ARM_START_MISSION）、审批人坐标原样传递、
 * 失败原因回写 FAILED、事件与扫描两条入队通道、租约防双执行。
 */
@ExtendWith(MockitoExtension.class)
class ApprovedCommandDispatcherTest {

    private static final int SYSID = 9;
    private static final int TENANT = 7;

    @Mock
    private RepositionExecutor executor;

    private ApprovalService approvals;
    private ApprovedCommandDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        approvals = new ApprovalService(300, 100, 3600, 604800);
        dispatcher = new ApprovedCommandDispatcher(approvals, executor);
        lenient().when(executor.perform(anyInt(), any(Double.class), any(Double.class),
                any(Double.class), any())).thenReturn(null);
    }

    private Map<String, Object> target(double lat, double lon, double alt) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("lat", lat);
        params.put("lon", lon);
        params.put("alt", alt);
        return params;
    }

    private ApprovalRequest approvedRequest(String action, Map<String, Object> params) {
        ApprovalRequest request = approvals.submit(SYSID, action, "unit-test", params, TENANT);
        approvals.approve(request.getId(), "alice", "ok", "", TENANT);
        return request;
    }

    private static void awaitSettled(ApprovalRequest request) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && !request.isExecuted()) {
            Thread.sleep(20);
        }
    }

    @Test
    @DisplayName("执行：避障申请单坐标原样交给执行器（审批人看到的就是执行的）")
    void executesApprovedRepositionWithApprovedParams() {
        ApprovalRequest request = approvedRequest("OBSTACLE_REPOSITION",
                target(45.0, -73.0, 50.0));

        dispatcher.execute(request.getId());

        verify(executor).perform(SYSID, 45.0, -73.0, 50.0, TENANT);
        assertThat(request.isExecuted()).isTrue();
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
        assertThat(request.getSettledAt()).isPositive();
    }

    @Test
    @DisplayName("执行：机队部署动作（FLEET_REPOSITION）走同一分发通道")
    void executesFleetReposition() {
        ApprovalRequest request = approvedRequest("FLEET_REPOSITION",
                target(22.59, 113.93, 120.0));

        dispatcher.execute(request.getId());

        verify(executor).perform(SYSID, 22.59, 113.93, 120.0, TENANT);
        assertThat(request.isExecuted()).isTrue();
    }

    @Test
    @DisplayName("执行：编队保持动作（FORMATION_REPOSITION）走同一分发通道")
    void executesFormationReposition() {
        Map<String, Object> params = target(22.591, 113.934, 30.0);
        params.put("formationId", 5);
        ApprovalRequest request = approvedRequest("FORMATION_REPOSITION", params);

        dispatcher.execute(request.getId());

        verify(executor).perform(SYSID, 22.591, 113.934, 30.0, TENANT);
        assertThat(request.isExecuted()).isTrue();
    }

    @Test
    @DisplayName("失败回写：执行器返回原因 → FAILED + executionError（需重新批准）")
    void failurePropagatesAsFailed() {
        ApprovalRequest request = approvedRequest("FLEET_REPOSITION",
                target(45.0, -73.0, 50.0));
        when(executor.perform(anyInt(), any(Double.class), any(Double.class),
                any(Double.class), any())).thenReturn("GUIDED_SWITCH_FAILED");

        dispatcher.execute(request.getId());

        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.getExecutionError()).contains("GUIDED_SWITCH_FAILED");
    }

    @Test
    @DisplayName("参数缺失：交给执行器 NaN 由执行器 fail-closed（本层不猜坐标）")
    void missingParamsPassedAsNaN() {
        ApprovalRequest request = approvedRequest("FLEET_REPOSITION", Map.of());
        when(executor.perform(eq(SYSID), any(Double.class), any(Double.class),
                any(Double.class), eq(TENANT))).thenReturn("INVALID_TARGET");

        dispatcher.execute(request.getId());

        verify(executor).perform(eq(SYSID), eq(Double.NaN), eq(Double.NaN),
                eq(Double.NaN), eq(TENANT));
        assertThat(request.getStatus()).isEqualTo(ApprovalRequest.Status.FAILED);
        assertThat(request.getExecutionError()).contains("INVALID_TARGET");
    }

    @Test
    @DisplayName("边界：非分发动作（ARM_START_MISSION）永不认领（不抢调度周期消费）")
    void neverClaimsSchedulerConsumedActions() {
        ApprovalRequest arm = approvals.submit(SYSID, "ARM_START_MISSION",
                "unattended-schedule", Map.of("dockId", 1L), TENANT);
        approvals.approve(arm.getId(), "alice", "", "", TENANT);

        dispatcher.execute(arm.getId());

        verify(executor, never()).perform(anyInt(), any(Double.class), any(Double.class),
                any(Double.class), any());
        assertThat(arm.isExecuted()).isFalse();
        assertThat(arm.getStatus()).isEqualTo(ApprovalRequest.Status.APPROVED);
    }

    @Test
    @DisplayName("租约：同一申请单重复分发只执行一次")
    void claimLeasePreventsDoubleExecution() {
        ApprovalRequest request = approvedRequest("OBSTACLE_REPOSITION",
                target(45.0, -73.0, 50.0));

        dispatcher.execute(request.getId());
        dispatcher.execute(request.getId());

        verify(executor, times(1)).perform(anyInt(), any(Double.class), any(Double.class),
                any(Double.class), any());
    }

    @Test
    @DisplayName("事件通道：批准事件入队后异步执行（HTTP 线程不执行命令）")
    void eventEnqueuesAndExecutesAsynchronously() throws InterruptedException {
        ApprovalRequest request = approvedRequest("OBSTACLE_REPOSITION",
                target(45.0, -73.0, 50.0));

        dispatcher.onApprovalApproved(new ApprovalApprovedEvent(request.getId(),
                "OBSTACLE_REPOSITION"));
        awaitSettled(request);

        assertThat(request.isExecuted()).isTrue();
        verify(executor).perform(SYSID, 45.0, -73.0, 50.0, TENANT);
    }

    @Test
    @DisplayName("扫描兜底：重启/丢事件后已批准分发动作仍会执行")
    void scanDispatchesApprovedRequests() throws InterruptedException {
        ApprovalRequest request = approvedRequest("FORMATION_REPOSITION",
                target(45.0, -73.0, 50.0));

        dispatcher.dispatchApproved();
        awaitSettled(request);

        assertThat(request.isExecuted()).isTrue();
        verify(executor).perform(SYSID, 45.0, -73.0, 50.0, TENANT);
    }

    @Test
    @DisplayName("事件通道：非分发动作的批准事件被忽略")
    void ignoresApprovedEventForSchedulerConsumedAction() throws InterruptedException {
        ApprovalRequest arm = approvals.submit(SYSID, "ARM_START_MISSION",
                "unattended-schedule", Map.of("dockId", 1L), TENANT);
        approvals.approve(arm.getId(), "alice", "", "", TENANT);

        dispatcher.onApprovalApproved(new ApprovalApprovedEvent(arm.getId(),
                "ARM_START_MISSION"));
        Thread.sleep(150); // 给异步线程一个执行窗口（若被误入队）

        verify(executor, never()).perform(anyInt(), any(Double.class), any(Double.class),
                any(Double.class), any());
        assertThat(arm.isExecuted()).isFalse();
    }
}
