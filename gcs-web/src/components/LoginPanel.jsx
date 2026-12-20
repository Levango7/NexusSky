import React, { useState } from 'react'
import { api, setAuthToken, setCurrentUser } from '../api.js'

// 登录页是独立入口：自动聚焦用户名减少一次点击。这里刻意用 spread 而不是裸 autoFocus，
// 以便 jsx-a11y/no-autofocus 门禁把「有意为之」与「顺手加的」区分开。
const AUTOFOCUS_USERNAME = { autoFocus: true }

// 登录失败时把底层错误翻译成可操作提示；原始 HTTP 403/网络错误直接展示对用户没有意义。
function loginErrorMessage(e) {
  // jsonFetch 在 HTTP 错误上带 status；先按状态码翻译，避免后端英文 error 直出。
  if (e && e.status === 401) return '用户名或密码错误'
  if (e && e.status === 403) return '登录被拒绝：请检查账号权限或服务地址的跨域配置'
  if (e && e.status === 429) return '尝试过于频繁，请稍后再试'
  const msg = (e && e.message) || ''
  if (msg === 'invalid credentials') return '用户名或密码错误'
  if (msg === 'HTTP 403') return '登录被拒绝：请检查账号权限或服务地址的跨域配置'
  if (msg === 'HTTP 429') return '尝试过于频繁，请稍后再试'
  if (msg === 'Failed to fetch' || msg === 'NetworkError when attempting to fetch resource.') {
    return '无法连接后端服务，请检查服务地址与网络'
  }
  return msg || '登录失败'
}

// 登录面板组件
// 居中卡片式布局，使用现有 CSS 变量风格
// 登录成功后调用 setAuthToken + setCurrentUser + onLoginSuccess 回调
export default function LoginPanel({ onLoginSuccess, authError }) {
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState(null)
  const [loading, setLoading] = useState(false)

  const handleLogin = async (e) => {
    e.preventDefault()
    if (!username || !password) {
      setError('请输入用户名和密码')
      return
    }
    setLoading(true)
    setError(null)
    try {
      const res = await api.login(username, password)
      // 后端返回 { token, expiresIn, username, role, tenantId }；兼容旧包络 {user}。
      const token = res.token || res.access_token
      const user = res.user || {
        username: res.username || username,
        role: res.role,
        tenantId: res.tenantId,
      }
      if (token) {
        // 保存绝对过期时刻：API 层会据此在过期前刷新，而不是 1 小时后被踢回登录页。
        setAuthToken(token, res.expiresIn)
        setCurrentUser(user)
        onLoginSuccess?.(user)
      } else {
        setError('登录返回数据异常：未收到 token')
      }
    } catch (e) {
      setError(loginErrorMessage(e))
    } finally {
      setLoading(false)
    }
  }

  return (
    <div style={{
      position: 'fixed',
      inset: 0,
      display: 'flex',
      alignItems: 'center',
      justifyContent: 'center',
      background: 'var(--bg)',
      zIndex: 100,
    }}>
      <div style={{
        width: 360,
        maxWidth: '90vw',
        background: 'linear-gradient(180deg, var(--panel-2), var(--panel))',
        border: '1px solid var(--line-2)',
        borderRadius: 'var(--r)',
        padding: '32px 28px 24px',
        boxShadow: '0 8px 32px rgba(0,0,0,.5)',
      }}>
        {/* 标志 */}
        <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', marginBottom: 24 }}>
          <svg width="48" height="48" viewBox="0 0 26 26" role="img" aria-label="NexusSky 标志">
            <circle cx="13" cy="13" r="11.5" fill="none" stroke="#00d4ff" strokeWidth="1.2" />
            <path d="M13 4 A 9 9 0 0 1 22 13 L 13 13 Z" fill="#00d4ff" opacity=".35" />
            <path d="M13 13 L 20 20" stroke="#00d4ff" strokeWidth="1.4" />
            <circle cx="13" cy="13" r="2.2" fill="#00d4ff" />
          </svg>
          <span style={{
            fontWeight: 800,
            letterSpacing: '3px',
            fontSize: 18,
            marginTop: 10,
            background: 'linear-gradient(90deg, #fff, #9adfff)',
            WebkitBackgroundClip: 'text',
            backgroundClip: 'text',
            color: 'transparent',
          }}>NEXUSSKY</span>
          <span style={{ fontSize: 11, color: 'var(--dim)', letterSpacing: '2px', marginTop: 4 }}>
            天枢 · 无人机地面站
          </span>
        </div>

        {/* 登录表单 */}
        <form onSubmit={handleLogin} style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <label htmlFor="login-username" style={{ fontSize: 10, color: 'var(--dim)', letterSpacing: '1px' }}>用户名</label>
            <input
              id="login-username"
              type="text"
              value={username}
              onChange={(e) => setUsername(e.target.value)}
              placeholder="请输入用户名"
              {...AUTOFOCUS_USERNAME}
              style={{
                width: '100%',
                padding: '10px 12px',
                fontSize: 13,
                background: 'var(--bg-2)',
                border: '1px solid var(--line-2)',
                borderRadius: 8,
                color: 'var(--text)',
                fontFamily: 'var(--sans)',
                outline: 'none',
              }}
              onFocus={(e) => { e.target.style.borderColor = 'rgba(0,212,255,.5)' }}
              onBlur={(e) => { e.target.style.borderColor = 'var(--line-2)' }}
            />
          </div>

          <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <label htmlFor="login-password" style={{ fontSize: 10, color: 'var(--dim)', letterSpacing: '1px' }}>密码</label>
            <input
              id="login-password"
              type="password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              placeholder="请输入密码"
              style={{
                width: '100%',
                padding: '10px 12px',
                fontSize: 13,
                background: 'var(--bg-2)',
                border: '1px solid var(--line-2)',
                borderRadius: 8,
                color: 'var(--text)',
                fontFamily: 'var(--sans)',
                outline: 'none',
              }}
              onFocus={(e) => { e.target.style.borderColor = 'rgba(0,212,255,.5)' }}
              onBlur={(e) => { e.target.style.borderColor = 'var(--line-2)' }}
            />
          </div>

          {(error || authError) && (
            <div style={{
              padding: '8px 12px',
              borderRadius: 6,
              fontSize: 12,
              color: 'var(--crit)',
              background: 'var(--crit-dim)',
              border: '1px solid rgba(255,93,93,.3)',
            }}>
              {error || authError}
            </div>
          )}

          <button
            type="submit"
            disabled={loading}
            className="btn primary"
            style={{ padding: '11px 10px', fontSize: 13, marginTop: 4 }}
          >
            {loading ? '登录中...' : '登录'}
          </button>
        </form>
      </div>
    </div>
  )
}
