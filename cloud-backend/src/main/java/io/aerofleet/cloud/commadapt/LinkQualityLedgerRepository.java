package io.aerofleet.cloud.commadapt;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;

/**
 * 连接质量历史台账仓库（V47）。
 *
 * <p>读路径按租户过滤（{@code findByTenantIdOrderByPeriodDayAsc}）；
 * 全局管理员域由控制器层显式处理（{@code TenantContext} 为 null）。
 */
@Repository
public interface LinkQualityLedgerRepository
        extends JpaRepository<LinkQualityLedgerEntity, Long> {

    /** 本租户全部快照（按日升序）。 */
    List<LinkQualityLedgerEntity> findByTenantIdOrderByPeriodDayAsc(Integer tenantId);

    /** 全部快照（全局管理员域）。 */
    List<LinkQualityLedgerEntity> findAllByOrderByPeriodDayAscTenantIdAsc();

    /** 单日快照（幂等 upsert 判重）。 */
    @Query("select l from LinkQualityLedgerEntity l "
            + "where l.tenantId = :tenantId and l.periodDay = :day")
    LinkQualityLedgerEntity findByTenantIdAndPeriodDay(
            @Param("tenantId") Integer tenantId, @Param("day") LocalDate day);
}
