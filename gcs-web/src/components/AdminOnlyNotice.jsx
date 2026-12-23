/**
 * 全局基础设施视图（无租户过滤的全局聚合列表）仅 ADMIN 可读时的统一占位。
 *
 * 背景（D4 裁决，PR #459）：`/mesh/topology`、`/mesh/links`、`/celltowers`、
 * `/celltowers/handovers`、`/rid/status` 都是**单实例运营视角**、不按租户过滤，
 * 后端对 OPERATOR/OBSERVER 返回 403。
 *
 * 为什么需要这个组件：这些面板原来的加载逻辑是 `.catch(() => null)`，
 * 403 被吞成 null 后界面渲染成"空列表"——看起来像"当前没有数据"，
 * 实际是"你没有权限"。占位把它换成语义明确的提示。
 *
 * 注意：前端隐藏/提示**不是安全边界**，真正的边界是后端 RBAC。
 */
export default function AdminOnlyNotice({ title, hint }) {
  return (
    <div className="page" data-testid="admin-only-notice">
      <h2 className="page-title">{title}</h2>
      <div
        style={{
          marginTop: 12,
          padding: '12px 14px',
          borderRadius: 6,
          border: '1px solid var(--warn)',
          background: 'var(--warn-dim)',
          color: 'var(--warn)',
          fontSize: 12,
          lineHeight: 1.7,
          maxWidth: 560,
        }}
      >
        <div style={{ fontWeight: 600, marginBottom: 4 }}>需要管理员权限</div>
        <div>
          该视图是无租户过滤的全局基础设施聚合，仅 ADMIN 角色可读
          （后端返回 403 Forbidden）。
        </div>
        {hint ? <div style={{ marginTop: 6, color: 'var(--dim-strong)' }}>{hint}</div> : null}
      </div>
    </div>
  )
}
