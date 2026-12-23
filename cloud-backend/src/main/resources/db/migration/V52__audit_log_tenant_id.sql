-- V52__audit_log_tenant_id.sql: audit_log 增加 tenant_id 维度，支撑多租户审计读取。
--
-- 背景：V21 的 audit_log 只有 9 列，没有租户归属。此前为了不让租户 ADMIN 借 ADMIN
-- 角色读到全平台审计，AuditController 对非全局管理员 fail-closed 403（见
-- AuditController.requireGlobalScope）。加列后租户 ADMIN 只能读本租户行。
--
-- 哈希链口径（重要）：tenant_id **不纳入** entry_hash 的规范串
-- （AuditService.computeHash 仍只用 prevHash+时间戳+userId+action+target+detail+ip）。
-- 因此历史行 tenant_id 为 NULL、哈希链照旧可校验，不会因为加列而全链断裂；
-- 代价是新列本身不受哈希保护（篡改 tenant_id 不会让 verifyChain 失败）。
-- 这是刻意取舍：历史链完整性优先于新字段防篡改。
--
-- 历史行 tenant_id 只能回填为 NULL（当初没有采集租户），不做猜测性回填。

ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS tenant_id INTEGER;

-- 租户 ADMIN 的读取路径：按 (tenant_id, id) 下推分页（最新在前）。
CREATE INDEX IF NOT EXISTS idx_audit_log_tenant_id ON audit_log (tenant_id, id);
