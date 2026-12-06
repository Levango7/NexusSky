import { describe, expect, it, vi } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import NavGroups from '../src/components/NavGroups.jsx'

function setup(over = {}) {
  const props = {
    view: 'fleetops',
    onSelect: vi.fn(),
    role: 'dispatch',
    onRoleChange: vi.fn(),
    budgetMode: null,
    isAdmin: false,
    ...over,
  }
  return { ...render(<NavGroups {...props} />), props }
}

describe('NavGroups：角色工作台导航', () => {
  it('调度角色只显示核心页签，冻结项不出现', () => {
    setup()
    for (const label of ['仪表盘', '机队协同', '航线模板', '智能巡检', '缺陷工单', '机巢']) {
      expect(screen.getByRole('button', { name: label })).toBeTruthy()
    }
    expect(screen.queryByRole('button', { name: '操控' })).toBeNull()
    expect(screen.queryByRole('button', { name: '编队' })).toBeNull()
    expect(screen.getByLabelText('切换角色工作台')).toHaveValue('dispatch')
  })

  it('飞手角色显示操控/围栏/气象/链路质量；更多抽屉只含扩展项', async () => {
    const user = userEvent.setup()
    setup({ role: 'pilot', view: 'control' })
    for (const label of ['仪表盘', '操控', '围栏', '气象', '链路质量']) {
      expect(screen.getByRole('button', { name: label })).toBeTruthy()
    }
    expect(screen.queryByRole('button', { name: '机队协同' })).toBeNull()
    await user.click(screen.getByRole('button', { name: /更多/ }))
    const menu = screen.getByRole('menu', { name: '更多视图' })
    expect(within(menu).getByRole('menuitem', { name: '3D 视图' })).toBeTruthy()
    expect(within(menu).getByRole('menuitem', { name: '健康管理' })).toBeTruthy()
    expect(within(menu).queryByRole('menuitem', { name: '编队' })).toBeNull()
    expect(within(menu).queryByRole('menuitem', { name: '编队表演' })).toBeNull()
  })

  it('切角色走 onRoleChange；点核心页/菜单项走 onSelect', async () => {
    const user = userEvent.setup()
    const { props } = setup({ role: 'pilot', view: 'control' })
    await user.selectOptions(screen.getByLabelText('切换角色工作台'), 'command')
    expect(props.onRoleChange).toHaveBeenCalledWith('command')

    await user.click(screen.getByRole('button', { name: '围栏' }))
    expect(props.onSelect).toHaveBeenCalledWith('geofence')

    await user.click(screen.getByRole('button', { name: /更多/ }))
    await user.click(screen.getByRole('menuitem', { name: '健康管理' }))
    expect(props.onSelect).toHaveBeenCalledWith('health')
  })

  it('管理抽屉只对 ADMIN 显示，且只含租户/用户', async () => {
    const user = userEvent.setup()
    const first = setup({ role: 'analyst', view: 'opsreport' })
    expect(screen.queryByRole('button', { name: /管理/ })).toBeNull()
    first.unmount()

    setup({ role: 'analyst', view: 'opsreport', isAdmin: true })
    await user.click(screen.getByRole('button', { name: /管理/ }))
    const menu = screen.getByRole('menu', { name: '管理视图' })
    expect(within(menu).getByRole('menuitem', { name: '租户管理' })).toBeTruthy()
    expect(within(menu).getByRole('menuitem', { name: '用户管理' })).toBeTruthy()
  })

  it('演示抽屉只对 ADMIN 开放，冻结项标注不用于生产', async () => {
    const user = userEvent.setup()
    const first = setup({ role: 'pilot', view: 'control' })
    expect(screen.queryByRole('button', { name: /演示/ })).toBeNull()
    first.unmount()

    const { props } = setup({ role: 'pilot', view: 'control', isAdmin: true })
    await user.click(screen.getByRole('button', { name: /演示/ }))
    const menu = screen.getByRole('menu', { name: '演示视图' })
    expect(within(menu).getByText('演示能力，不用于生产')).toBeTruthy()
    await user.click(within(menu).getByRole('menuitem', { name: '编队' }))
    expect(props.onSelect).toHaveBeenCalledWith('formation')
  })

  it('预算档位隐藏的核心页签置灰并给出原因', () => {
    setup({ budgetMode: 'toy' })
    expect(screen.getByRole('button', { name: '仪表盘' })).toBeEnabled()
    expect(screen.getByRole('button', { name: '机队协同' })).toBeEnabled()
    const route = screen.getByRole('button', { name: '航线模板' })
    const inspect = screen.getByRole('button', { name: '智能巡检' })
    expect(route).toBeDisabled()
    expect(inspect).toBeDisabled()
    expect(route).toHaveAttribute('title', '航线模板：当前预算档位未包含此能力')
  })
})
