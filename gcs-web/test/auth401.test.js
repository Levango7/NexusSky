import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import {
  api, setAuthToken, clearAuthToken, getAuthToken, isAuthenticated,
  setCurrentUser, getCurrentUser,
} from '../src/api.js'

// P0-3 回归（2026-10-12）：旧实现在 401 时 location.reload()，而"防循环"守卫判的是
// location.pathname.includes('/login')——本前端是 SPA（视图切换不产生路由），那个守卫
// 恒为假，于是：① 登录输错密码也整页刷新，错误提示被毁掉（用户只见页面闪一下）；
// ② 作业中任何后台 401 把整个页面连现场一起刷掉。
// 修法：只发 nexus-auth-expired 事件，由 useAuth 翻登录态。这里钉住"不再刷新"。
describe('401 处理：不整页刷新，改为发事件 + 抛错', () => {
  let reloadSpy
  let eventCount
  let lastEvent

  beforeEach(() => {
    clearAuthToken()
    // 形状合法即可（api.js 只校验 header.payload.signature 三段，不验签）
    setAuthToken('eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c2ln')
    reloadSpy = vi.fn()
    // jsdom 的 location.reload 不可直接 spy：整体替换全局 location（只保留本测试要用的字段）
    vi.stubGlobal('location', { pathname: '/whatever-slot', reload: reloadSpy })
    eventCount = 0
    lastEvent = null
    window.addEventListener('nexus-auth-expired', (e) => {
      eventCount++
      lastEvent = e
    })
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('401：不调 location.reload，发 nexus-auth-expired，且错误信息可被调用方显示', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      status: 401,
      ok: false,
      json: async () => ({ error: 'bad credentials' }),
    }))

    await expect(api.listDrones()).rejects.toThrow(/认证已过期/)

    expect(reloadSpy).not.toHaveBeenCalled()
    expect(eventCount).toBe(1)
    expect(lastEvent.detail.message).toContain('认证已过期')
  })

  it('401 会清掉令牌（后续请求不再带旧的）', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      status: 401,
      ok: false,
      json: async () => ({ error: 'expired' }),
    }))

    await expect(api.listDrones()).rejects.toThrow()
    // 再发一次：不应再带 Authorization 头
    await expect(api.listDrones()).rejects.toThrow()
    const calls = fetch.mock.calls
    // 令牌已清：第二次请求的 fetch 参数里不再有 Authorization
    const secondInit = calls[1][1] || {}
    const headers = secondInit.headers || {}
    expect(headers.Authorization).toBeUndefined()
  })

  // 2026-12-21：登录接口自身的 401 是「账号或密码错误」，不是「令牌过期」。旧实现对它
  // 同样发过期事件——useAuth 收到后把「认证已过期，请重新登录」钉进 authError，登录页
  // 就拿这句话当输错密码的提示。
  it('登录接口的 401：不发 nexus-auth-expired，把后端给的原因抛给登录表单', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      status: 401,
      ok: false,
      json: async () => ({ error: 'invalid credentials' }),
    }))

    await expect(api.login('admin', 'wrong')).rejects.toThrow('invalid credentials')

    expect(reloadSpy).not.toHaveBeenCalled()
    expect(eventCount, '登录失败不得翻成「认证过期」').toBe(0)
  })
})

describe('认证接口与会话续期', () => {
  beforeEach(() => {
    clearAuthToken()
    setAuthToken('legacy.jwt.token')
    setCurrentUser({ username: 'legacy', role: 'OBSERVER', tenantId: 1 })
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    clearAuthToken()
  })

  it('登录 401 不被当作会话过期：不广播 nexus-auth-expired，错误保留后端原因', async () => {
    const events = []
    const listener = (e) => events.push(e.detail)
    window.addEventListener('nexus-auth-expired', listener)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      json: async () => ({ error: 'invalid credentials' }),
    }))
    try {
      await expect(api.login('root', 'bad')).rejects.toThrow('invalid credentials')
      expect(events).toHaveLength(0)
      // 这个 describe 的 beforeEach 建立的旧会话不应被一次登录失败清掉
      expect(isAuthenticated()).toBe(true)
    } finally {
      window.removeEventListener('nexus-auth-expired', listener)
    }
  })

  it('临近过期时自动单飞刷新：并发请求只刷一次，新 token/role 生效', async () => {
    clearAuthToken()
    setAuthToken('old.jwt.token', 30)
    setCurrentUser({ username: 'root', role: 'OPERATOR', tenantId: 1 })
    let refreshCalls = 0
    let droneCalls = 0
    vi.stubGlobal('fetch', vi.fn(async (url, init = {}) => {
      if (String(url) === '/api/v1/auth/refresh') {
        refreshCalls++
        expect(init.method).toBe('POST')
        expect(init.headers.Authorization).toBe('Bearer old.jwt.token')
        return {
          ok: true,
          status: 200,
          json: async () => ({
            token: 'new.jwt.token', expiresIn: 3600, role: 'ADMIN', tenantId: 9,
          }),
        }
      }
      if (String(url) === '/api/v1/drones') {
        droneCalls++
        expect(init.headers.Authorization).toBe('Bearer new.jwt.token')
        return { ok: true, status: 200, json: async () => [] }
      }
      throw new Error('unexpected url: ' + url)
    }))

    const [a, b] = await Promise.all([api.listDrones(), api.listDrones()])
    expect(a).toEqual([])
    expect(b).toEqual([])
    expect(refreshCalls).toBe(1)
    expect(droneCalls).toBe(2)
    expect(getAuthToken()).toBe('new.jwt.token')
    expect(getCurrentUser()).toMatchObject({ username: 'root', role: 'ADMIN', tenantId: 9 })
  })
})
