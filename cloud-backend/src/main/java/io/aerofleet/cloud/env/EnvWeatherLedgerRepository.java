package io.aerofleet.cloud.env;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;

/**
 * 环境气象条件历史台账仓库（V49）。
 *
 * <p>读路径按租户过滤（{@code findByTenantIdOrderByPeriodDayAsc}）；
 * 全局管理员域由控制器层显式处理（{@code TenantContext} 为 null）。
 */
@Repository
public interface EnvWeatherLedgerRepository
        extends JpaRepository<EnvWeatherLedgerEntity, Long> {

    /** 本租户全部快照（按日升序）。 */
    List<EnvWeatherLedgerEntity> findByTenantIdOrderByPeriodDayAsc(Integer tenantId);

    /** 全部快照（全局管理员域）。 */
    List<EnvWeatherLedgerEntity> findAllByOrderByPeriodDayAscTenantIdAsc();

    /** 单日快照（幂等 upsert 判重）。 */
    @Query("select e from EnvWeatherLedgerEntity e "
            + "where e.tenantId = :tenantId and e.periodDay = :day")
    EnvWeatherLedgerEntity findByTenantIdAndPeriodDay(
            @Param("tenantId") Integer tenantId, @Param("day") LocalDate day);
}
