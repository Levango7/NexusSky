import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, cleanup } from '@testing-library/react'
import LoginPanel from '../src/components/LoginPanel.jsx'
import {
  api, clearAuthToken, getCurrentUser,
} from '../src/api.js'

describe('LoginPanel：登录响应的角色、过期时刻与错误口径', () => {
  beforeEach(() => {
    clearAuthToken()
    sessionStorage.clear()
  })

  afterEach(() => {
    cleanup()
    vi.restoreAllMocks()
    clearAuthToken()
    sessionStorage.clear()
    delete global.fetch
  })

  it('登录成功保存服务端 role/tenantId 与 expiresIn，管理员会话不会落成观察者', async () => {
    vi.spyOn(api, 'login').mockResolvedValue({
      token: 'eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJhZG1pbiJ9.c2ln',
      expiresIn: 3600,
      username: 'root',
      role: 'ADMIN',
      tenantId: 3,
    })
    const onLoginSuccess = vi.fn()
    render(<LoginPanel onLoginSuccess={onLoginSuccess} />)
    fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'root' } })
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'secret' } })
    fireEvent.click(screen.getByRole('button', { name: '登录' }))

    await waitFor(() => expect(onLoginSuccess).toHaveBeenCalledTimes(1))
    expect(getCurrentUser()).toMatchObject({ username: 'root', role: 'ADMIN', tenantId: 3 })
    expect(onLoginSuccess.mock.calls[0][0]).toMatchObject({ role: 'ADMIN', tenantId: 3 })
    const expiresAt = Number(sessionStorage.getItem('nexus_auth_expires_at'))
    expect(expiresAt).toBeGreaterThan(Date.now() + 3500 * 1000)
  })

  it('401 登录失败显示“用户名或密码错误”，不广播会话过期', async () => {
    const authEvents = []
    const listener = (e) => authEvents.push(e.detail)
    window.addEventListener('nexus-auth-expired', listener)
    global.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      json: async () => ({ error: 'invalid credentials' }),
    })
    try {
      render(<LoginPanel onLoginSuccess={vi.fn()} />)
      fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'root' } })
      fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'wrong' } })
      fireEvent.click(screen.getByRole('button', { name: '登录' }))
      expect(await screen.findByText('用户名或密码错误')).toBeTruthy()
      expect(authEvents).toHaveLength(0)
      expect(sessionStorage.getItem('nexus_auth_token')).toBeNull()
    } finally {
      window.removeEventListener('nexus-auth-expired', listener)
    }
  })

})
