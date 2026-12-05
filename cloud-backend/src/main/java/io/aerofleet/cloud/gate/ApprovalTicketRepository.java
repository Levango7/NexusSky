package io.aerofleet.cloud.gate;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 审批申请单仓库（V45）。
 *
 * <p>恢复查询只取「未终态 + 保留期内的终态」：PENDING/APPROVED 必须重建；
 * 终态只在保留/冷却窗口内需要（同键去重与分发动作冷却），超期行由
 * 清理任务裁剪，不进内存。
 */
@Repository
public interface ApprovalTicketRepository extends JpaRepository<ApprovalTicketEntity, Long> {

    List<ApprovalTicketEntity> findAllByOrderByIdAsc();

    @Query("select t from ApprovalTicketEntity t "
            + "where t.status in ('PENDING', 'APPROVED') "
            + "or (t.settledAt is not null and t.settledAt > :cutoff)")
    List<ApprovalTicketEntity> findRestoreCandidates(@Param("cutoff") long cutoff);

    @Modifying
    @Transactional
    @Query("delete from ApprovalTicketEntity t where t.id in :ids")
    void deleteByIds(@Param("ids") List<Long> ids);
}
