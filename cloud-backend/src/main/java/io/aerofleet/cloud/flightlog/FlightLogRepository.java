package io.aerofleet.cloud.flightlog;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * FlightLog Spring Data JPA Repository。
 * <p>
 * 提供 {@link FlightLogEntity} 的 CRUD 操作和派生查询方法，
 * 用于飞行日志的数据库持久化路径。
 * 当 {@code aerofleet.flightlog.persist-to-db=true} 时由 {@link FlightLogService} 使用。
 */
@Repository
public interface FlightLogRepository extends JpaRepository<FlightLogEntity, Long> {

    /** 查找指定类型和 sysid 的所有日志记录。 */
    List<FlightLogEntity> findByTypeAndSysid(String type, int sysid);

    /**
     * 查找指定类型和 sysid 的**末尾 N 条**（id 倒序）——启动时重建内存轨迹历史用
     * （{@code FlightTrackStore.restoreTrackHistoryFromFlightLog}）。带 Pageable
     * 而不是全量再截尾：1 机 1 天 1Hz 就是 8.6 万行，重启路径不该为 3600 点拉整天。
     * 排序用 id（自增主键即写入顺序，与 JSONL 追加顺序同口径，见上方排序说明）。
     */
    List<FlightLogEntity> findByTypeAndSysid(String type, int sysid,
                                             org.springframework.data.domain.Pageable pageable);

    // 下面四个按时间范围查询一律带 ORDER BY timestamp, id：FlightLogService 的
    // limit 语义是"取列表末尾（最新）N 条"，没有确定排序时到底返回哪 N 条由执行
    // 计划决定（换 PostgreSQL 或走索引就可能翻成最旧的 N 条）。id 作次级键，
    // 消掉同毫秒并列的不确定性（自增主键即写入顺序，与 JSONL 追加顺序同口径）。

    /** 查找指定时间范围内的所有日志记录（时间升序）。 */
    List<FlightLogEntity> findByTimestampBetweenOrderByTimestampAscIdAsc(Instant start, Instant end);

    /** 查找指定类型、sysid 和时间范围内的日志记录（时间升序）。 */
    List<FlightLogEntity> findByTypeAndSysidAndTimestampBetweenOrderByTimestampAscIdAsc(
            String type, int sysid, Instant start, Instant end);

    /** 查找指定类型和时间范围内的日志记录（时间升序）。 */
    List<FlightLogEntity> findByTypeAndTimestampBetweenOrderByTimestampAscIdAsc(String type, Instant start, Instant end);

    /** 查找指定 sysid 和时间范围内的日志记录（时间升序）。 */
    List<FlightLogEntity> findBySysidAndTimestampBetweenOrderByTimestampAscIdAsc(int sysid, Instant start, Instant end);

    /**
     * 取时间范围内**最新的至多 N 条**，租户/类型/sysid 三个过滤条件均可为空（空=不过滤）。
     * <p>
     * 这是 {@link FlightLogService#query} 的唯一"取最新 N 条"入口：{@code flight_log}
     * 每个遥测点一行（1 机 1 天 1Hz ≈ 8.6 万行），先全量取回再 {@code subList} 截尾
     * 等于把整天数据拖进堆 —— JSONL 路径早已改用定长环形缓冲，DB 路径此前没有对齐。
     * <p>
     * <b>租户必须一起下推</b>：若先按全局取最新 N 行、再在内存里按租户过滤，
     * 当最新 N 行恰好都属于别的租户时，本租户会少返甚至空手而归（而它明明有数据）。
     * <p>
     * 排序用 {@code timestamp DESC, id DESC}（{@code id} 消掉同毫秒并列的不确定性），
     * 与既有四个升序方法的"末尾=最新"口径一致；调用方拿到的仍是**最新在前**，
     * 需要旧→新顺序时自行反转。
     *
     * @param start    起始时间（含）
     * @param end      截止时间（含）
     * @param tenantId 租户 ID；{@code null}=全局管理员（不过滤）
     * @param type     事件类型；{@code null}=不过滤
     * @param sysid    飞机编号；{@code null}=不过滤
     * @param pageable 必须只含分页（{@code PageRequest.of(0, limit)}），排序由 JPQL 固定
     * @return 最新在前的至多 {@code limit} 条
     */
    @Query("select e from FlightLogEntity e "
            + "where e.timestamp between :start and :end "
            + "and (:tenantId is null or e.tenantId = :tenantId) "
            + "and (:type is null or e.type = :type) "
            + "and (:sysid is null or e.sysid = :sysid) "
            + "order by e.timestamp desc, e.id desc")
    List<FlightLogEntity> findNewestFirst(@Param("start") Instant start,
                                          @Param("end") Instant end,
                                          @Param("tenantId") Integer tenantId,
                                          @Param("type") String type,
                                          @Param("sysid") Integer sysid,
                                          org.springframework.data.domain.Pageable pageable);

    /**
     * 不限条数的轨迹查询（{@code trackFor(day, sysid, limit<=0)} 的 DB 路径）：时间升序。
     * <p>
     * 与派生方法 {@link #findByTypeAndSysidAndTimestampBetweenOrderByTimestampAscIdAsc}
     * 的区别：**租户谓词下推 SQL**（{@code null}=全局管理员不过滤）。派生方法不带租户条件，
     * 再在内存里 {@code isVisibleTo} 过滤——租户用户的请求会把**其他租户**同一架机的
     * 整天行都拉进堆（全检 #35）。
     */
    @Query("select e from FlightLogEntity e "
            + "where e.type = :type and e.sysid = :sysid "
            + "and e.timestamp between :start and :end "
            + "and (:tenantId is null or e.tenantId = :tenantId) "
            + "order by e.timestamp asc, e.id asc")
    List<FlightLogEntity> findTrackAsc(@Param("type") String type,
                                       @Param("sysid") int sysid,
                                       @Param("start") Instant start,
                                       @Param("end") Instant end,
                                       @Param("tenantId") Integer tenantId);

    /**
     * 保留策略用：删除 {@code cutoff} 之前的全部行（flight_log 无租户/类型条件，整表按时间裁剪）。
     * <p>
     * 单条 bulk DELETE，不把实体加载进持久化上下文；事务标在 Repository 方法上
     * （调用方是定时任务，没有请求事务）。
     *
     * @param cutoff 截止时间，早于此的记录被删除
     * @return 删除行数
     */
    @Modifying
    @Transactional
    @Query("delete from FlightLogEntity e where e.timestamp < :cutoff")
    int deleteOlderThan(@Param("cutoff") Instant cutoff);

    /**
     * 冷归档前的行数核对：与归档清单里的 {@code rows} 比对，不一致就不许删。
     * <p>
     * 这是一次全量索引计数，千万行级约 1–2 秒，每天一次可接受——用这点时间换
     * "删的行一定在文件里"是划算的。
     */
    @Query("select count(e) from FlightLogEntity e where e.timestamp < :cutoff")
    long countByTimestampBefore(@Param("cutoff") Instant cutoff);

    /**
     * 归档范围内的行数核对（{@code id <= maxId AND timestamp < cutoff}，与
     * {@link #deleteArchived(long, Instant)} 同一谓词）。
     * <p>
     * 与 {@link #countByTimestampBefore(Instant)} 的区别：单轮归档有上限
     * （{@code aerofleet.flightlog.archive.max-rows}）时，库里可能还有 id 更大、
     * 留给下一轮归档的行；拿全量计数比对会恒判 mismatch 导致永远不删。
     * 用 id 上界圈定"本次文件应覆盖的集合"才是正确的比对口径。
     */
    @Query("select count(e) from FlightLogEntity e where e.id <= :maxId and e.timestamp < :cutoff")
    long countArchivedRange(@Param("maxId") long maxId, @Param("cutoff") Instant cutoff);

    /**
     * 只删除**已归档**范围内的行：{@code id <= maxId} 圈定本次落盘的最大 id，
     * {@code timestamp < cutoff} 保持与归档查询同一谓词。
     * <p>
     * 为什么不直接 {@link #deleteOlderThan(Instant)}：归档之后若有补采/时钟回拨的行
     * 以更小的 timestamp 写入，它的 id 更大、不在本次文件里，按时间删会把它一起删掉；
     * 按 id 上界删则它留到下一轮归档。反过来，{@code id <= maxId} 但时间已过 cutoff 的行
     * （时钟前跳）不会被删——下次归档也轮不到它，这正是"宁可留、不可丢"。
     *
     * @param maxId  本次归档的最大 id（含）
     * @param cutoff 归档截止时刻（不含）
     * @return 删除行数
     */
    @Modifying
    @Transactional
    @Query("delete from FlightLogEntity e where e.id <= :maxId and e.timestamp < :cutoff")
    int deleteArchived(@Param("maxId") long maxId, @Param("cutoff") Instant cutoff);

    /**
     * 归档范围内的「核对 + 删除」结果。
     *
     * @param pending 库内同谓词的行数（删除前快照计数）
     * @param deleted 实际删除行数（核对不一致时恒为 0，未执行删除）
     */
    record PurgeOutcome(long pending, int deleted) {
    }

    /**
     * 核对与删除放在<b>同一事务（REPEATABLE READ）</b>里执行——消除
     * {@link #countArchivedRange} 与 {@link #deleteArchived} 分两次独立事务时
     * 「核对通过后被并发写入/改写，实际删除集合已不同于核对集合」的 TOCTOU 窗口
     * （代码审查 P1-3 / 安全审计 F-20）。
     * <p>
     * 语义（fail-closed）：先在同一快照下计数，只有 {@code pending == expectedRows}
     * 才执行删除；否则只返回计数、一行不删，由调用方记 {@code rows_mismatch} 指标。
     * 删除后调用方仍以 {@code deleted != expectedRows} 判 {@code delete_mismatch}。
     * <p>
     * 默认方法 + {@code @Transactional}：Spring Data 仓库代理把事务拦截器套在 default 方法上，
     * {@link #deleteArchived} 以 REQUIRED 加入同一事务；{@code pending != expectedRows} 时直接
     * 返回、不执行删除。集成用例（FlightLogArchiveTest）覆盖计数不符不删、删除异常记指标等行为分支。
     *
     * @param maxId        本次归档的最大 id（含）
     * @param cutoff       归档截止时刻（不含）
     * @param expectedRows 归档文件里的行数（清单 rows）
     * @return 快照计数与实际删除数
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    default PurgeOutcome purgeArchivedRange(long maxId, Instant cutoff, long expectedRows) {
        long pending = countArchivedRange(maxId, cutoff);
        if (pending != expectedRows) {
            return new PurgeOutcome(pending, 0);
        }
        return new PurgeOutcome(pending, deleteArchived(maxId, cutoff));
    }
}