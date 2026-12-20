import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import LoginPanel from '../src/components/LoginPanel.jsx'
import { api } from '../src/api.js'

vi.mock('../src/api.js', () => ({
  api: { login: vi.fn() },
  setAuthToken: vi.fn(),
  setCurrentUser: vi.fn(),
}))

/**
 * 登录失败提示（2026-12-21）。
 *
 * 缺陷：后端对错误密码回 401 {error:"invalid credentials"}。api.js 的 401 分支此前
 *       一律按「令牌过期」处理（抛「认证已过期，请重新登录」+ 发过期事件），登录页于是
 *       把这句话当成输错密码的提示——对一个还没登录过的人说「认证已过期」。
 * 这里钉住登录表单自己的那一半：拿到后端原因后翻译成可操作文案，且不显示过期提示。
 * （api.js 的那一半见 auth401.test.js「登录接口的 401」。）
 */

beforeEach(() => {
  api.login.mockReset()
})
afterEach(() => {
  vi.clearAllMocks()
})

const submit = (username, password) => {
  render(<LoginPanel onLoginSuccess={vi.fn()} />)
  fireEvent.change(screen.getByLabelText('用户名'), { target: { value: username } })
  fireEvent.change(screen.getByLabelText('密码'), { target: { value: password } })
  fireEvent.click(screen.getByRole('button', { name: '登录' }))
}

describe('LoginPanel 登录失败提示', () => {
  it('密码错误（后端 invalid credentials）⇒ 显示「用户名或密码错误」，不是「认证已过期」', async () => {
    api.login.mockRejectedValue(new Error('invalid credentials'))
    submit('admin', 'wrong-password')

    await waitFor(() => expect(screen.getByText('用户名或密码错误')).toBeTruthy())
    expect(screen.queryByText(/认证已过期/)).toBeNull()
  })

  it('未收到可识别原因时退回通用文案，不显示空白', async () => {
    api.login.mockRejectedValue(new Error('HTTP 500'))
    submit('admin', 'whatever')

    await waitFor(() => expect(screen.getByText('HTTP 500')).toBeTruthy())
  })

  it('空表单不发请求', () => {
    submit('', '')
    expect(screen.getByText('请输入用户名和密码')).toBeTruthy()
    expect(api.login).not.toHaveBeenCalled()
  })
})
