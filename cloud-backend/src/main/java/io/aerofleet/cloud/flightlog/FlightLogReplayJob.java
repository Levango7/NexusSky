package io.aerofleet.cloud.flightlog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * JSONL 回补定时任务。
 * <p>
 * 背景：{@link FlightLogService} 在数据库写入失败（分区缺失、连接中断）或写入队列满时，
 * 会把记录降级追加到 {@code flight-YYYY-MM-DD.jsonl}，避免丢账；但历史上没有任何机制把它们
 * 补写回数据库，只能手工处理（而 {@code docs/capacity-planning.md} 曾声称"按 seq 幂等补写"）。
 * 本任务按分钟扫描这些文件，调用 {@link FlightLogService#replayPendingJsonl()} 自动补写。
 * <p>
 * 安全性：补写是幂等的（V42 的 {@code (tenant_id, sysid, seq)} 唯一索引 + 逐文件检查点），
 * 故障时停在当前行、下一轮续写；{@code persist-to-db=false} 或关闭开关时直接跳过。
 * <p>
 * 多副本注意：本任务与其余 {@code @Scheduled} 一样未加分布式锁。多副本同时回补时，
 * seq 非空的行由唯一索引去重，seq 为空的历史行理论上可能重复——上线多副本前应纳入
 * leader lock（见发布运维项）。单副本部署下无此问题。
 */
@Component
public class FlightLogReplayJob {

    private static final Logger log = LoggerFactory.getLogger(FlightLogReplayJob.class);

    private final FlightLogService flightLogService;

    public FlightLogReplayJob(FlightLogService flightLogService) {
        this.flightLogService = flightLogService;
    }

    /** 每分钟回补一轮；启动后延迟 2 分钟，避开启动期的迁移/预热。 */
    @Scheduled(fixedDelayString = "${aerofleet.flightlog.replay-interval-ms:60000}",
            initialDelayString = "${aerofleet.flightlog.replay-initial-delay-ms:120000}")
    public void replayPendingJsonl() {
        try {
            FlightLogService.ReplayResult result = flightLogService.replayPendingJsonl();
            if (result.ran() && !"no-files".equals(result.reason())) {
                log.debug("flight log replay: {}", result);
            }
        } catch (Exception e) {
            // 兜底：任何异常都不应让调度线程退出
            log.warn("flight log replay job failed: {}", String.valueOf(e));
        }
    }
}
