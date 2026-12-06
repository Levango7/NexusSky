import React, { useEffect, useRef, useState } from 'react'
import { isPanelAvailable } from '../api.js'
import { VIEW_PANEL_MAP } from '../hooks/useUI.js'
import {
  WORKBENCH_ROLES,
  adminViews,
  coreViewsFor,
  extensionViewsFor,
  frozenViews,
  labelOf,
} from '../nav/workbenchGroups.js'

/**
 * 顶栏角色工作台导航（2026-12-05，IA-2）。
 *
 * 与旧 `VIEW_GROUPS` 的差别：不再把 46 个视图按技术域摊成 8 个下拉，而是按
 * **当前角色**只显示核心页签（3–5 个）+ 一个「更多」抽屉；冻结项不进客户导航，
 * ADMIN 另有「演示」（冻结项，标注不用于生产）与「管理」抽屉。
 * 角色切换器只改导航预设，不是 RBAC。
 *
 * 预算档位过滤沿用 `VIEW_PANEL_MAP + isPanelAvailable`：核心/扩展/管理都先过滤，
 * 全被隐藏的分组不出现。交互可达性保持：aria-haspopup/expanded、role=menu、
 * Esc 与点击外部关闭。
 */
export default function NavGroups({ view, onSelect, role, onRoleChange, budgetMode, isAdmin }) {
  const [open, setOpen] = useState(null) // 'more' | 'admin' | null
  const ref = useRef(null)

  useEffect(() => {
    if (!open) return undefined
    const onDocDown = (e) => {
      if (ref.current && !ref.current.contains(e.target)) setOpen(null)
    }
    const onKeyDown = (e) => {
      if (e.key === 'Escape') setOpen(null)
    }
    document.addEventListener('mousedown', onDocDown)
    document.addEventListener('keydown', onKeyDown)
    return () => {
      document.removeEventListener('mousedown', onDocDown)
      document.removeEventListener('keydown', onKeyDown)
    }
  }, [open])

  const available = (v) => isPanelAvailable(VIEW_PANEL_MAP[v], budgetMode)
  // 核心页签不因预算档位隐藏：置灰并说明原因（用户能看到能力存在但当前版本不含）。
  // 扩展/管理仍按档位过滤，避免「更多」里堆一串不可用项。
  const core = coreViewsFor(role)
  const extensions = extensionViewsFor(role).filter(available)
  const admin = isAdmin ? adminViews().filter(available) : []
  // 演示白名单的默认入口：仅 ADMIN；不开放公共 ?demo=1 开关。
  const demo = isAdmin ? frozenViews().filter(available) : []

  const menuFor = (key, label, views, note) => {
    if (!views.length) return null
    const isOpen = open === key
    const active = views.includes(view)
    return (
      <div className="nav-group" key={key}>
        <button
          type="button"
          className={`nav-group-btn ${active ? 'active' : ''}`}
          aria-haspopup="menu"
          aria-expanded={isOpen}
          title={`${label}：${views.map(labelOf).join(' / ')}`}
          onClick={() => setOpen(isOpen ? null : key)}
        >
          {label}
          <span className="caret" aria-hidden="true" />
        </button>
        {isOpen && (
          <div className="nav-menu" role="menu" aria-label={`${label}视图`}>
            {note && <div className="nav-menu-note">{note}</div>}
            {views.map((v) => (
              <button
                type="button"
                key={v}
                role="menuitem"
                className={`nav-item ${view === v ? 'current' : ''}`}
                onClick={() => {
                  onSelect(v)
                  setOpen(null)
                }}
              >
                {labelOf(v)}
              </button>
            ))}
          </div>
        )}
      </div>
    )
  }

  return (
    <nav className="nav-groups" ref={ref} aria-label="角色工作台导航">
      <label className="role-switch" title="切换角色工作台（只改导航预设，不是权限）">
        <span className="role-switch-label">角色</span>
        <select
          value={role}
          aria-label="切换角色工作台"
          onChange={(e) => {
            onRoleChange(e.target.value)
            setOpen(null)
          }}
        >
          {WORKBENCH_ROLES.map((r) => (
            <option key={r.key} value={r.key}>
              {r.label}
            </option>
          ))}
        </select>
      </label>

      {core.map((v) => {
        const ok = available(v)
        return (
          <button
            type="button"
            key={v}
            className={`nav-group-btn ${view === v ? 'active' : ''}`}
            title={ok ? labelOf(v) : `${labelOf(v)}：当前预算档位未包含此能力`}
            disabled={!ok}
            aria-current={view === v ? 'page' : undefined}
            onClick={() => {
              onSelect(v)
              setOpen(null)
            }}
          >
            {labelOf(v)}
          </button>
        )
      })}

      {menuFor('more', '更多', extensions)}
      {menuFor('demo', '演示', demo, '演示能力，不用于生产')}
      {menuFor('admin', '管理', admin)}
    </nav>
  )
}
