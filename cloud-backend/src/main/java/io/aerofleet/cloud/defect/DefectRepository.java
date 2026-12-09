package io.aerofleet.cloud.defect;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 缺陷仓储。
 *
 * <p><b>租户口径</b>：{@code tenant_id} 存的是字符串形态的租户号（与
 * {@code dock} 表同一形态；见 {@code V24__defect_workorder_tables.sql} 的
 * {@code tenant_id VARCHAR(50)}）。所有**按租户可见**的读路径都必须走带
 * {@code TenantId} 的派生方法——不带租户条件的 {@code findAll} 只允许出现在
 * 全局管理员域（{@code TenantContext} 为 null）。
 */
public interface DefectRepository extends JpaRepository<DefectEntity, Long> {
    List<DefectEntity> findByStatusInOrderByCreatedAtDesc(List<String> statuses);
    List<DefectEntity> findByCreatedAtBetweenOrderByCreatedAtDesc(long from, long to);
    List<DefectEntity> findByKindAndStatusIn(String kind, List<String> statuses);
    List<DefectEntity> findByTowerNoAndStatusInOrderByCreatedAtDesc(String towerNo, List<String> statuses);
    List<DefectEntity> findByTowerNoInAndStatusInOrderByCreatedAtDesc(List<String> towerNos, List<String> statuses);

    // ---- 租户可见性（新增）----

    /** 本租户的全部缺陷（按创建时间倒序）。 */
    List<DefectEntity> findByTenantIdOrderByCreatedAtDesc(String tenantId);

    /** 本租户 + 指定状态。 */
    List<DefectEntity> findByTenantIdAndStatusInOrderByCreatedAtDesc(String tenantId, List<String> statuses);

    /** 本租户 + 杆塔号 + 指定状态。 */
    List<DefectEntity> findByTenantIdAndTowerNoAndStatusInOrderByCreatedAtDesc(
            String tenantId, String towerNo, List<String> statuses);

    /** 本租户 + 时间窗（报告导出用）。 */
    List<DefectEntity> findByTenantIdAndCreatedAtBetweenOrderByCreatedAtDesc(
            String tenantId, long from, long to);

    /**
     * 未归属（{@code tenant_id IS NULL}）且处于指定状态的缺陷。
     *
     * <p>用于"归属未知的观测"做去重时，只在未归属集合内折叠——绝不跨租户去重。
     */
    List<DefectEntity> findByTenantIdIsNullAndStatusInOrderByCreatedAtDesc(List<String> statuses);
}
