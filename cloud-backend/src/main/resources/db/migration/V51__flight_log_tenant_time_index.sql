-- V51__flight_log_tenant_time_index.sql: 把 flight_log 的租户索引从「含 task_id」换成「纯时间窗」。
--
-- 背景（2026-12 索引评审）：
--   V42 建了 idx_flight_log_tenant_task_time (tenant_id, task_id, timestamp)，
--   理由是「按任务裁剪、任务审计」。但 FlightLogRepository 里没有任何按 task_id
--   的查询——任务归因（task_id）目前只写不读，仓库里唯一的任务维度读取路径尚未实现。
--   实际在跑的时间窗查询都是「某租户 + 时间范围 + 最新 N 条」：
--     findNewestFirst / findByTimestampBetween... / findByTypeAndSysidAndTimestampBetween...
--   task_id 放在第二列会把时间列挤到第三位，时间窗只能当索引过滤条件用。
--
-- 实测（1000 万行、PG 15.19、租户 5 个、单机 200 架，「最新 500 条」）：
--   (tenant_id, task_id, timestamp)：1h 43 ms / 24h 62 ms / 7d 515 ms
--   (tenant_id, timestamp)          ：1h 1 ms / 24h 1 ms / 7d 1 ms（Index Scan Backward + LIMIT 提前终止）
--   管理台全租户 1d（不带 tenant）与单机点查都不受影响（各自走 seq scan / sysid 索引）。
--
-- 顺序：先建新索引，再删旧索引，避免出现「没有租户索引」的窗口。
-- 若将来实现任务回放，应加**部分索引**（只覆盖有 task_id 的行），而不是把 task_id 塞回全量索引：
--   CREATE INDEX idx_flight_log_task_time ON flight_log (task_id, timestamp) WHERE task_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_flight_log_tenant_time
    ON flight_log (tenant_id, timestamp);

DROP INDEX IF EXISTS idx_flight_log_tenant_task_time;
