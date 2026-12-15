import { useCallback, useState } from 'react'
import ConfirmDialog from './ConfirmDialog.jsx'

/**
 * Promise 化的二次确认：替代 window.confirm。
 * 用法：const [confirm, confirmDialog] = useConfirm()
 *      if (!(await confirm({ title, message, danger: true }))) return
 * 组件返回的 confirmDialog 必须渲染在 JSX 里。
 */
export function useConfirm() {
  const [request, setRequest] = useState(null)

  const confirm = useCallback((options) => new Promise((resolve) => {
    setRequest({ ...options, resolve })
  }), [])

  const dialog = (
    <ConfirmDialog
      open={!!request}
      title={request?.title || '确认'}
      message={request?.message || ''}
      confirmText={request?.confirmText}
      cancelText={request?.cancelText}
      danger={request?.danger}
      onConfirm={() => {
        const current = request
        setRequest(null)
        current?.resolve(true)
      }}
      onCancel={() => {
        const current = request
        setRequest(null)
        current?.resolve(false)
      }}
    />
  )

  return [confirm, dialog]
}
