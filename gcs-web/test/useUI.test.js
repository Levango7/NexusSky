import { beforeEach, describe, expect, it } from 'vitest'
import { act, renderHook } from '@testing-library/react'
import useUI from '../src/hooks/useUI.js'

describe('useUI：角色工作台状态', () => {
  beforeEach(() => {
    localStorage.clear()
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
})
