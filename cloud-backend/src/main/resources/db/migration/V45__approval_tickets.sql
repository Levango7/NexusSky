-- V45__approval_tickets.sql: 自动命令审批申请单落库（2026-12-05）
--
-- 背景：ApprovalService 的 PENDING/APPROVED 申请单此前是纯内存
-- ConcurrentHashMap——重启后未消费批准丢失，只能靠审计哈希链事后追溯。
-- 本表把申请单快照落库，服务启动时读穿重建内存缓存；审计链仍然保留历史。
--
-- 设计口径：
-- 1) id 由应用内存发号器产生（BIGINT，非 DB identity），与既有 API
--    契约一致；启动水合时 idGenerator 跳到 max(id)+1，跨重启不复用。
-- 2) status/decided_by 等用 VARCHAR(@Enumerated(STRING) 存名字)，与
--    V30 维护记录同一纪律：改枚举名即数据迁移，不存 ordinal。
-- 3) params 存 JSON 文本（事件快照，不是可聚合实体）；数字类型在
--    ApprovalService 的去重比较中做数值等价，避免 Jackson 整数
--    Integer/Long 往返导致同键申请被误判为不同键。
-- 4) created_at/expires_at/decided_at 等用 epoch 毫秒 BIGINT，不做
--    时区换算（与内存时期口径一致）。
-- 5) tenant_id 可空：null = 未归属/全局，与 ApprovalRequest.getTenantId 一致。

CREATE TABLE approval_tickets (
    id              BIGINT PRIMARY KEY,
    sysid           INTEGER NOT NULL,
    action          VARCHAR(64) NOT NULL,
    source          VARCHAR(128),
    params_json     TEXT NOT NULL,
    tenant_id       INTEGER,
    status          VARCHAR(32) NOT NULL,
    decided_by      VARCHAR(128),
    decided_at      BIGINT,
    decision_reason TEXT,
    executed        BOOLEAN NOT NULL DEFAULT FALSE,
    execution_error TEXT,
    claimed_by      VARCHAR(128),
    claimed_at      BIGINT,
    settled_at      BIGINT,
    created_at      BIGINT NOT NULL,
    expires_at      BIGINT NOT NULL
);

CREATE INDEX idx_approval_tickets_status ON approval_tickets (status);
CREATE INDEX idx_approval_tickets_tenant ON approval_tickets (tenant_id);
