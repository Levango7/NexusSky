import { useCallback, useState } from 'react'
import Modal from './Modal.jsx'

// 输入弹窗打开即聚焦输入框：这是用户下一步动作，且弹窗有焦点陷阱/Esc 退出。
// spread 形式便于 jsx-a11y/no-autofocus 区分「有意聚焦」与随意加 autoFocus。
const AUTOFOCUS_INPUT = { autoFocus: true }

const btnBase = {
  fontSize: 11,
  padding: '5px 14px',
  borderRadius: 3,
  cursor: 'pointer',
  background: 'transparent',
  border: '1px solid var(--line-2)',
  color: 'var(--dim)',
}

/**
 * Promise 化的文本输入弹窗：替代 window.prompt。
 * 返回输入字符串；用户取消返回 null。
 */
export function usePrompt() {
  const [request, setRequest] = useState(null)
  const [value, setValue] = useState('')

  const prompt = useCallback((options) => new Promise((resolve) => {
    setValue(options?.initialValue || '')
    setRequest({ ...options, resolve })
  }), [])

  const submit = () => {
    const text = value.trim()
    if (request?.required && !text) return
    const current = request
    setRequest(null)
    current?.resolve(text)
  }

  const cancel = () => {
    const current = request
    setRequest(null)
    current?.resolve(null)
  }

  const dialog = (
    <Modal open={!!request} onClose={cancel} title={request?.title || '请输入'} width={380}>
      <div style={{ display: 'flex', flexDirection: 'column', gap: 10, minWidth: 320 }}>
        <div style={{ fontSize: 13, color: 'var(--text)' }}>{request?.title || '请输入'}</div>
        {request?.message && (
          <div style={{ fontSize: 11, color: 'var(--dim)', lineHeight: 1.6 }}>{request.message}</div>
        )}
        <label htmlFor="prompt-input" style={{ fontSize: 11, color: 'var(--dim)' }}>{request?.label || '输入'}</label>
        <input
          id="prompt-input"
          {...AUTOFOCUS_INPUT}
          value={value}
          onChange={(e) => setValue(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') submit()
            if (e.key === 'Escape') cancel()
          }}
          style={{
            background: 'var(--panel)',
            border: '1px solid var(--line-2)',
            borderRadius: 4,
            color: 'var(--text)',
            fontSize: 12,
            padding: '7px 9px',
          }}
        />
        <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
          <button onClick={cancel} style={btnBase}>取消</button>
          <button
            onClick={submit}
            disabled={request?.required && !value.trim()}
            style={{
              ...btnBase,
              border: '1px solid var(--cyan)',
              color: 'var(--cyan)',
              opacity: request?.required && !value.trim() ? 0.5 : 1,
              cursor: request?.required && !value.trim() ? 'not-allowed' : 'pointer',
            }}
          >
            确认
          </button>
        </div>
      </div>
    </Modal>
  )

  return [prompt, dialog]
}
