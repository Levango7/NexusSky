import { beforeEach, describe, expect, it } from 'vitest'
import { act, renderHook } from '@testing-library/react'
import useUI from '../src/hooks/useUI.js'

describe('useUI：角色工作台状态', () => {
  beforeEach(() => {
    localStorage.clear()
    window.history.replaceState({}, '', '/')
  })

  it('初始角色跟随持久化视图', () => {
    localStorage.setItem('nexus_last_view', 'geofence')
    const first = renderHook(() => useUI())
    expect(first.result.current.view).toBe('geofence')
    expect(first.result.current.role).toBe('pilot')
    first.unmount()
  })

  it('切角色后当前页不属于新角色则落到默认页，并持久化角色', () => {
    const { result } = renderHook(() => useUI())
    expect(result.current.role).toBe('pilot')

    act(() => result.current.setRole('dispatch'))
    expect(result.current.role).toBe('dispatch')
    expect(result.current.view).toBe('fleetops')
    expect(localStorage.getItem('nexus_last_role')).toBe('dispatch')
  })

  it('丐版下切角色落到首个可用核心页，不停在被预算隐藏的默认页', () => {
    const { result } = renderHook(() => useUI())
    act(() => result.current.setRole('dispatch'))
    act(() => result.current.setBudgetMode('toy'))
    act(() => result.current.setRole('command'))

    // 指挥默认页 emergency 属千元级，丐版不可用；共享仪表盘仍可用。
    expect(result.current.view).toBe('dashboard')
  })

  it('管理视图不被角色兜底踢走', () => {
    localStorage.setItem('nexus_last_view', 'tenants')
    const { result } = renderHook(() => useUI())
    expect(result.current.view).toBe('tenants')
  })

  it('旧 ?view= 深链优先于本地持久化，并切到视图所属角色', () => {
    localStorage.setItem('nexus_last_view', 'control')
    window.history.replaceState({}, '', '/?view=dock')
    const { result } = renderHook(() => useUI())
    expect(result.current.view).toBe('dock')
    expect(result.current.role).toBe('dispatch')
    expect(result.current.viewNotice).toBeNull()
  })

  it('冻结视图深链不静默跳转：返回角色工作台并提示能力未包含', () => {
    window.history.replaceState({}, '', '/?view=formation')
    const { result } = renderHook(() => useUI())
    expect(result.current.view).toBe('control')
    expect(result.current.role).toBe('pilot')
    expect(result.current.viewNotice.kind).toBe('frozen')
    expect(result.current.viewNotice.message).toContain('编队')
    expect(result.current.viewNotice.message).toContain('未包含在当前试点版本')
  })

  it('未知视图深链给出链接失效提示；关闭后不再显示', () => {
    window.history.replaceState({}, '', '/?view=no-such-view')
    const { result } = renderHook(() => useUI())
    expect(result.current.viewNotice.kind).toBe('unknown')
    expect(result.current.viewNotice.message).toContain('no-such-view')
    act(() => result.current.dismissViewNotice())
    expect(result.current.viewNotice).toBeNull()
  })

  it('切视图会清掉深链提示', () => {
    window.history.replaceState({}, '', '/?view=formation')
    const { result } = renderHook(() => useUI())
    act(() => result.current.setView('geofence'))
    expect(result.current.view).toBe('geofence')
    expect(result.current.viewNotice).toBeNull()
  })
})
