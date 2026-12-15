package io.aerofleet.cloud.defect;

import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.cloud.vision.CaptureService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工单租户隔离回归。
 *
 * <p>与缺陷同源的问题：{@code work_orders.tenant_id} 一直存在，但
 * {@code WorkOrderService.list()} 走裸 {@code findAllByOrderByCreatedAtDesc}、
 * {@code get(id)} 不判可见性、{@code create(...)} 也不校验被引用缺陷的归属。
 * 后果是 {@code GET /api/v1/defects/work-orders} 同样跨租户可读，并且可以用
 * 别人的缺陷 id 建一张工单——工单会回显 {@code defectIds}，等于把别租户的缺陷 id
 * 读出去的旁路。
 */
@DisplayName("工单租户隔离：列表/详情按租户过滤，派单不得引用他租户缺陷")
class WorkOrderTenantIsolationTest {

    private WorkOrderRepository orders;
    private WorkOrderDefectRefRepository refs;
    private DefectRepository defects;
    private WorkOrderService svc;

    @BeforeEach
    void setUp() {
        orders = mock(WorkOrderRepository.class);
        refs = mock(WorkOrderDefectRefRepository.class);
        defects = mock(DefectRepository.class);
        svc = new WorkOrderService(orders, refs, defects,
                new WorkOrderStateMachine(), mock(CaptureService.class));
        when(orders.save(any(WorkOrderEntity.class))).thenAnswer(inv -> {
            WorkOrderEntity w = inv.getArgument(0);
            if (w.id == null) {
                w.id = 1L;
            }
            return w;
        });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private WorkOrderEntity order(long id, String tenantId) {
        WorkOrderEntity w = new WorkOrderEntity();
        w.id = id;
        w.tenantId = tenantId;
        w.title = "处置 #" + id;
        w.status = "OPEN";
        return w;
    }

    private DefectEntity defect(long id, String tenantId) {
        DefectEntity d = new DefectEntity();
        d.id = id;
        d.tenantId = tenantId;
        d.kind = "CRACK";
        d.status = "OPEN";
        return d;
    }

    @Test
    @DisplayName("列表：租户会话只走带 tenantId 的查询")
    void listIsTenantScoped() {
        WorkOrderEntity mine = order(1, "42");
        when(orders.findByTenantIdOrderByCreatedAtDesc("42")).thenReturn(List.of(mine));

        TenantContext.setTenantId(42);
        assertThat(svc.list()).containsExactly(mine);
        verify(orders, never()).findAllByOrderByCreatedAtDesc();
    }

    @Test
    @DisplayName("全局管理员看全部；NO_ACCESS 什么都看不到")
    void globalAndNoAccessScopes() {
        when(orders.findAllByOrderByCreatedAtDesc()).thenReturn(List.of(order(1, "42"), order(2, null)));

        TenantContext.setTenantId(null);
        assertThat(svc.list()).hasSize(2);

        TenantContext.setTenantId(TenantContext.NO_ACCESS);
        assertThat(svc.list()).isEmpty();
    }

    @Test
    @DisplayName("越权取工单：与\"不存在\"同一应答")
    void getForeignOrderBehavesLikeNotFound() {
        when(orders.findById(9L)).thenReturn(Optional.of(order(9, "43")));

        TenantContext.setTenantId(42);
        assertThatThrownBy(() -> svc.get(9L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown work order 9");
    }

    @Test
    @DisplayName("越权流转：不能改别人的工单状态")
    void transitionOnForeignOrderRejected() {
        when(orders.findByIdForUpdate(9L)).thenReturn(Optional.of(order(9, "43")));

        TenantContext.setTenantId(42);
        assertThatThrownBy(() -> svc.transition(9L, WorkOrderStateMachine.Transition.DISPATCH, "派单"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown work order 9");
        // 冻结实现口径：流转必须走加锁查询，不能退回裸 findById（并发丢更新）
        verify(orders).findByIdForUpdate(9L);
        verify(orders, never()).save(any(WorkOrderEntity.class));
    }

    @Test
    @DisplayName("派单不得引用他租户的缺陷（否则 defectIds 会把别人的缺陷 id 读出去）")
    void createRejectsForeignDefect() {
        when(defects.findById(7L)).thenReturn(Optional.of(defect(7, "43")));

        TenantContext.setTenantId(42);
        assertThatThrownBy(() -> svc.create("派单", null, List.of(7L), "42"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown defect 7");
        verify(orders, never()).save(any(WorkOrderEntity.class));
    }

    @Test
    @DisplayName("派单写入当前租户归属")
    void createStampsTenant() {
        when(defects.findById(7L)).thenReturn(Optional.of(defect(7, "42")));

        TenantContext.setTenantId(42);
        WorkOrderEntity w = svc.create("派单", null, List.of(7L), "42");

        ArgumentCaptor<WorkOrderEntity> captor = ArgumentCaptor.forClass(WorkOrderEntity.class);
        verify(orders).save(captor.capture());
        assertThat(w.tenantId).isEqualTo("42");
    }
}
