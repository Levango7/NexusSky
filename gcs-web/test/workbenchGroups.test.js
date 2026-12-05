import { describe, expect, it } from 'vitest'
import { VIEW_LABELS } from '../src/nav/viewGroups.js'
import {
  ADMIN_ROLE,
  ALL_VIEW_KEYS,
  CORE_VIEW_KEYS,
  SHARED_ROLE,
  VIEW_HOME,
  VIEW_TIER,
  WORKBENCH_ROLES,
  adminViews,
  coreViewsFor,
  defaultViewFor,
  extensionViewsFor,
  firstAvailableViewFor,
  frozenViews,
  isFrozenView,
  isViewInRole,
  roleOf,
  tierOf,
  viewForRole,
} from '../src/nav/workbenchGroups.js'

describe('workbenchGroups：46 键全部有归属', () => {
  it('VIEW_HOME 与 VIEW_LABELS 一一对应，无孤儿/无多余/无重复', () => {
    const labels = Object.keys(VIEW_LABELS)
    expect(ALL_VIEW_KEYS.length).toBe(46)
    expect(new Set(ALL_VIEW_KEYS).size).toBe(46)
    expect([...ALL_VIEW_KEYS].sort()).toEqual([...labels].sort())
    expect(Object.keys(VIEW_HOME).length).toBe(46)
  })

  it('核心 15：共享 1 + 飞手 4 + 调度 5 + 指挥 3 + 分析 2', () => {
    expect(CORE_VIEW_KEYS.length).toBe(15)
    const byRole = {}
    for (const v of CORE_VIEW_KEYS) {
      const r = roleOf(v)
      byRole[r] = (byRole[r] ?? 0) + 1
    }
    expect(byRole).toEqual({
      [SHARED_ROLE]: 1,
      pilot: 4,
      dispatch: 5,
      command: 3,
      analyst: 2,
    })
  })

  it('扩展 19 / 冻结 10 / 管理 2', () => {
    const tiers = Object.values(VIEW_HOME).map((x) => x.tier)
    expect(tiers.filter((x) => x === VIEW_TIER.EXTENSION).length).toBe(19)
    expect(frozenViews().length).toBe(10)
    expect(adminViews()).toEqual(['tenants', 'users'])
  })

  it('每个角色都有核心页签；共享仪表盘在最前', () => {
    for (const role of WORKBENCH_ROLES) {
      const core = coreViewsFor(role.key)
      expect(core[0]).toBe('dashboard')
      expect(core.length).toBeGreaterThanOrEqual(3)
      expect(core.length).toBeLessThanOrEqual(6)
    }
    expect(coreViewsFor('pilot')).toEqual([
      'dashboard',
      'control',
      'geofence',
      'weather',
      'linkquality',
    ])
    expect(coreViewsFor('dispatch')).toEqual([
      'dashboard',
      'fleetops',
      'routetpl',
      'inspection',
      'defect',
      'dock',
    ])
    expect(coreViewsFor('command')).toEqual(['dashboard', 'emergency', 'unifiedcmd', 'mesh'])
    expect(coreViewsFor('analyst')).toEqual(['dashboard', 'opsreport', 'cveval'])
  })

  it('扩展按角色归属，冻结不进入任何客户角色导航', () => {
    expect(extensionViewsFor('pilot')).toEqual([
      'scene3d',
      'tracking',
      'dronelock',
      'health',
      'trajectory3d',
    ])
    expect(extensionViewsFor('dispatch')).toEqual(['mapping'])
    expect(extensionViewsFor('command')).toContain('satlink')
    expect(extensionViewsFor('analyst')).toEqual(['rid'])
    expect(extensionViewsFor('pilot')).not.toContain('formation')
    expect(isViewInRole('formation', 'pilot')).toBe(false)
    expect(isViewInRole('thermal', 'dispatch')).toBe(false)
    expect(isViewInRole('aidecision', 'command')).toBe(false)
    for (const v of frozenViews()) expect(isFrozenView(v)).toBe(true)
  })

  it('角色归属 / 深链兜底 / 默认视图', () => {
    expect(roleOf('control')).toBe('pilot')
    expect(roleOf('dashboard')).toBe(SHARED_ROLE)
    expect(tierOf('tenant')).toBe(null)
    expect(tierOf('tenants')).toBe(VIEW_TIER.ADMIN)
    expect(isViewInRole('dashboard', 'pilot')).toBe(true)
    expect(isViewInRole('dashboard', 'command')).toBe(true)
    expect(isViewInRole('control', 'dispatch')).toBe(false)
    expect(viewForRole('control', 'pilot')).toBe('control')
    expect(viewForRole('control', 'dispatch')).toBe('fleetops')
    expect(viewForRole('formation', 'pilot')).toBe('control')
    expect(viewForRole('tenants', 'analyst')).toBe('opsreport')
    expect(defaultViewFor('pilot')).toBe('control')
    expect(defaultViewFor('unknown-role')).toBe('fleetops')
  })

  it('预算过滤下的角色落点：默认页可用就保留，否则取首个可用核心页', () => {
    const toy = (v) => v === 'dashboard' || v === 'fleetops'
    expect(firstAvailableViewFor('dispatch', toy)).toBe('fleetops')
    expect(firstAvailableViewFor('pilot', toy)).toBe('dashboard')
    expect(firstAvailableViewFor('command', toy)).toBe('dashboard')
    expect(firstAvailableViewFor('analyst', toy)).toBe('dashboard')
    expect(firstAvailableViewFor('pilot')).toBe('control')
  })

  it('ADMIN 视图不混入客户角色', () => {
    for (const v of adminViews()) {
      expect(roleOf(v)).toBe(ADMIN_ROLE)
      expect(isViewInRole(v, 'pilot')).toBe(false)
      expect(isViewInRole(v, 'dispatch')).toBe(false)
      expect(isViewInRole(v, 'command')).toBe(false)
      expect(isViewInRole(v, 'analyst')).toBe(false)
    }
  })
})
