package io.aerofleet.cloud.health;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;

/**
 * 无人机状态历史台账仓库（V48）。
 *
 * <p>读路径按租户过滤（{@code findByTenantIdOrderByPeriodDayAsc}）；
 * 全局管理员域由控制器层显式处理（{@code TenantContext} 为 null）。
 */
@Repository
public interface DroneStatusLedgerRepository
        extends JpaRepository<DroneStatusLedgerEntity, Long> {

    /** 本租户全部快照（按日升序）。 */
    List<DroneStatusLedgerEntity> findByTenantIdOrderByPeriodDayAsc(Integer tenantId);

    /** 全部快照（全局管理员域）。 */
    List<DroneStatusLedgerEntity> findAllByOrderByPeriodDayAscTenantIdAsc();

    /** 单日快照（幂等 upsert 判重）。 */
    @Query("select d from DroneStatusLedgerEntity d "
            + "where d.tenantId = :tenantId and d.periodDay = :day")
    DroneStatusLedgerEntity findByTenantIdAndPeriodDay(
            @Param("tenantId") Integer tenantId, @Param("day") LocalDate day);
}
