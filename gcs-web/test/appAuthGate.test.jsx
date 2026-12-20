import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { render, screen, cleanup } from '@testing-library/react'
import { clearAuthToken } from '../src/api.js'

// 未登录时 App 只渲染 LoginPanel；数据 hooks 一挂载就抛错，证明它们没有提前启动。
vi.mock('../src/hooks/useDrones.js', () => ({
  default: () => { throw new Error('useDrones 不应在登录前挂载') },
}))
vi.mock('../src/hooks/useWebSocket.js', () => ({
  default: () => { throw new Error('useWebSocket 不应在登录前挂载') },
}))

import App from '../src/App.jsx'

describe('App 认证门：未登录不启动数据轮询/WebSocket', () => {
  beforeEach(() => clearAuthToken())
  afterEach(() => { cleanup(); clearAuthToken() })

  it('只渲染登录面板，数据 hooks 保持未挂载', () => {
    render(<App />)
    expect(screen.getByRole('button', { name: '登录' })).toBeTruthy()
    expect(screen.getByLabelText('用户名')).toBeTruthy()
  })
})
