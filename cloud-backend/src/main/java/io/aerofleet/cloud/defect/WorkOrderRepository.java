package io.aerofleet.cloud.defect;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 工单仓储。
 *
 * <p>租户口径与 {@link DefectRepository} 一致：{@code tenant_id} 为字符串形态的
 * 租户号；按租户可见的读路径必须走带 {@code TenantId} 的派生方法。
 */
public interface WorkOrderRepository extends JpaRepository<WorkOrderEntity, Long> {
    /**
     * 状态流转专用：对工单行加悲观写锁，避免两个调度并发 dispatch/resolve/cancel
     * 时后写覆盖前写（读-改-写没有版本列）。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from WorkOrderEntity w where w.id = :id")
    Optional<WorkOrderEntity> findByIdForUpdate(@Param("id") Long id);

    List<WorkOrderEntity> findAllByOrderByCreatedAtDesc();
    List<WorkOrderEntity> findByCreatedAtBetweenOrderByCreatedAtDesc(long from, long to);

    /** 本租户的全部工单（按创建时间倒序）。 */
    List<WorkOrderEntity> findByTenantIdOrderByCreatedAtDesc(String tenantId);

    /** 本租户 + 时间窗（报告导出用）。 */
    List<WorkOrderEntity> findByTenantIdAndCreatedAtBetweenOrderByCreatedAtDesc(
            String tenantId, long from, long to);
}
