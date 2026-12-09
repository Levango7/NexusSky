package io.aerofleet.cloud.defect;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 工单仓储。
 *
 * <p>租户口径与 {@link DefectRepository} 一致：{@code tenant_id} 为字符串形态的
 * 租户号；按租户可见的读路径必须走带 {@code TenantId} 的派生方法。
 */
public interface WorkOrderRepository extends JpaRepository<WorkOrderEntity, Long> {
    List<WorkOrderEntity> findAllByOrderByCreatedAtDesc();
    List<WorkOrderEntity> findByCreatedAtBetweenOrderByCreatedAtDesc(long from, long to);

    /** 本租户的全部工单（按创建时间倒序）。 */
    List<WorkOrderEntity> findByTenantIdOrderByCreatedAtDesc(String tenantId);

    /** 本租户 + 时间窗（报告导出用）。 */
    List<WorkOrderEntity> findByTenantIdAndCreatedAtBetweenOrderByCreatedAtDesc(
            String tenantId, long from, long to);
}
