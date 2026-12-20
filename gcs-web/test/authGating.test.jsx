import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, act, waitFor } from '@testing-library/react'
import App from '../src/App.jsx'
import { clearAuthToken } from '../src/api.js'

/**
 * 登录态决定工作台子树的挂载（2026-12-21）。
 *
 * 缺陷：App 此前把 useDrones / useWebSocket 与其他 hook 一起提在顶层，未登录时只做
 *       条件 return ——hook 早就跑起来了：
 *         · useDrones 每 2s（退避到 30s）轮询 /drones，未登录 ⇒ 401 ⇒ 过期事件 ⇒
 *           登录页打开 2 秒后凭空出现「认证已过期，请重新登录」；
 *         · useWebSocket 无票建连被拒后无限退避重连；登出后连接不断。
 * 修法：App 只保留 useAuth + 门控，其余 hook 挪进 GcsWorkbench，随登录态挂载/卸载。
 *
 * 这里钉的是症状：未登录时零请求、零 WebSocket、无过期提示；登录后轮询与连接启动；
 * 登出后轮询停止、连接关闭。全程走真实登录表单（不 resetModules——那会让模块图出两份）。
 */

const JWT = { status: 200, ok: true, json: async () => ({ token: 'st.x.y' }) }
const LOGIN = {
  status: 200,
  ok: true,
  json: async () => ({
    token: 'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJhZG1pbiJ9.c2ln',
    user: { username: 'admin', role: 'ADMIN' },
  }),
}
const DRONES = [{ sysid: 1, online: true }]

class FakeWebSocket {
  static instances = []
  constructor(url) {
    this.url = url
    this.close = vi.fn()
    FakeWebSocket.instances.push(this)
  }
}

let fetchSpy

const login = async () => {
  fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'admin' } })
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'correct-password' } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
  // 登录表单消失 = 工作台已挂载
  await waitFor(() => expect(screen.queryByRole('button', { name: '登录' })).toBeNull())
}

beforeEach(() => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  FakeWebSocket.instances = []
  vi.stubGlobal('WebSocket', FakeWebSocket)
  fetchSpy = vi.fn(async (url) => {
    if (url === '/api/v1/auth/login') return LOGIN
    if (url === '/api/v1/drones') return { status: 200, ok: true, json: async () => DRONES }
    if (url === '/api/v1/auth/stream-token') return JWT
    // 其余（选中机的 telemetry / track / 当日历史等）一律回空对象：本文件只测门控，
    // 任何 401 都会把界面翻回登录页、把断言引到别的方向去。
    return { status: 200, ok: true, json: async () => ({}) }
  })
  vi.stubGlobal('fetch', fetchSpy)
  clearAuthToken()
  sessionStorage.clear()
  localStorage.clear()
  // 仪表盘视图只挂 DashboardPanel（纯展示），避免在 jsdom 里实例化 MapLibre
  localStorage.setItem('nexus_last_view', 'dashboard')
})
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  clearAuthToken()
  sessionStorage.clear()
  localStorage.clear()
})

describe('登录态门控：未登录不轮询、不建连', () => {
  it('登录页停 60 秒：零请求、零 WebSocket、没有「认证已过期」', async () => {
    render(<App />)
    expect(screen.getByRole('button', { name: '登录' })).toBeTruthy()

    await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })

    expect(fetchSpy, '未登录不得发起任何 API 请求（旧实现 2 秒后即轮询 /drones）').not.toHaveBeenCalled()
    expect(FakeWebSocket.instances, '未登录不得建 WebSocket').toHaveLength(0)
    expect(screen.queryByText(/认证已过期/)).toBeNull()
  })
})

describe('登录态门控：已登录才启动，登出即停止', () => {
  it('登录后轮询与 WS 启动；登出后连接关闭、不再有新请求', async () => {
    render(<App />)
    await login()
    await act(async () => { await vi.advanceTimersByTimeAsync(2000) })

    expect(fetchSpy.mock.calls.some(([url]) => url === '/api/v1/drones')).toBe(true)
    expect(FakeWebSocket.instances).toHaveLength(1)
    const ws = FakeWebSocket.instances[0]
    // 登出按钮只存在于工作台顶栏
    expect(screen.getByTitle('登出')).toBeTruthy()

    const callsAtLogout = fetchSpy.mock.calls.length
    fireEvent.click(screen.getByTitle('登出'))

    expect(screen.getByRole('button', { name: '登录' })).toBeTruthy()
    expect(ws.close, '登出必须关闭遥测连接').toHaveBeenCalled()

    await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
    expect(fetchSpy.mock.calls.length, '登出后不得继续轮询（旧实现在登录页后面继续打请求）').toBe(callsAtLogout)
    expect(FakeWebSocket.instances, '登出后不得重连').toHaveLength(1)
  })
})
