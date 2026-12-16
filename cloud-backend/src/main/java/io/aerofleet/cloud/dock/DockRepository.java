package io.aerofleet.cloud.dock;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface DockRepository extends JpaRepository<DockEntity, Long> {
    Optional<DockEntity> findBySn(String sn);
    /** 托管机 sysid → 机巢（P1-10：DJI Cloud API 栈按 sysid 找网关机巢）。 */
    Optional<DockEntity> findByDroneSysid(Integer droneSysid);
    List<DockEntity> findByTenantIdOrderById(String tenantId);
    /** 带 limit 的租户列表（HTTP 列表端点用）。 */
    List<DockEntity> findByTenantIdOrderById(String tenantId, Pageable pageable);
}
