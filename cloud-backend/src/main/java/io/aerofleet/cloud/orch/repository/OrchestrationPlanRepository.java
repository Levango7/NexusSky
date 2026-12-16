package io.aerofleet.cloud.orch.repository;

import io.aerofleet.cloud.orch.entity.OrchestrationPlanEntity;
import io.aerofleet.cloud.orch.enums.PlanStatus;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 编排计划 JPA Repository。
 *
 * 提供 OrchestrationPlanEntity 的持久化 CRUD 操作及按状态查询能力。
 */
@Repository
public interface OrchestrationPlanRepository extends JpaRepository<OrchestrationPlanEntity, Long> {

    /**
     * 按计划状态查询编排计划列表。
     *
     * @param status 计划状态
     * @return 匹配状态的编排计划列表
     */
    List<OrchestrationPlanEntity> findByStatus(PlanStatus status);

    /**
     * 按租户 ID 查询编排计划列表。
     *
     * @param tenantId 租户 ID
     * @return 属于该租户的编排计划列表
     */
    List<OrchestrationPlanEntity> findByTenantId(Integer tenantId);

    /** 带 limit 的租户列表（HTTP 列表端点用）。 */
    List<OrchestrationPlanEntity> findByTenantId(Integer tenantId, Pageable pageable);
}