import { describe, it, expect, vi, afterEach } from 'vitest'
import { render, screen, fireEvent, cleanup } from '@testing-library/react'
import Modal from '../src/components/common/Modal.jsx'
import ConfirmDialog from '../src/components/common/ConfirmDialog.jsx'

/**
 * 通用弹窗无障碍契约（PR3b 善后：从 #356 的 Modal/ConfirmDialog 移植时补的直测）。
 *
 * 钉住三件会被"重构顺手改坏"的事：
 * 1) dialog 语义（role/aria-modal/aria-label）——没有它屏幕阅读器不识别弹窗；
 * 2) Esc 关闭走 onClose——此前各面板自绘遮罩，Esc 完全失效；
 * 3) 破坏性确认默认焦点落在「取消」——误按 Enter 不能删数据。
 */

afterEach(cleanup)

describe('common/Modal', () => {
  it('渲染 dialog 语义，Esc 触发 onClose', () => {
    const onClose = vi.fn()
    render(
      <Modal open title="测试弹窗" onClose={onClose}>
        <div>内容</div>
      </Modal>,
    )
    const dialog = screen.getByRole('dialog')
    expect(dialog.getAttribute('aria-modal')).toBe('true')
    expect(dialog.getAttribute('aria-label')).toBe('测试弹窗')
    fireEvent.keyDown(dialog, { key: 'Escape' })
    expect(onClose).toHaveBeenCalledTimes(1)
  })

  it('open=false 时不渲染', () => {
    render(
      <Modal open={false} title="x" onClose={() => {}}>
        <div>内容</div>
      </Modal>,
    )
    expect(screen.queryByRole('dialog')).toBeNull()
  })
})

describe('common/ConfirmDialog', () => {
  it('危险操作默认焦点在取消；确认/取消各自回调', () => {
    const onConfirm = vi.fn()
    const onCancel = vi.fn()
    render(
      <ConfirmDialog
        open
        danger
        title="删除围栏"
        message="确认删除该围栏？"
        onConfirm={onConfirm}
        onCancel={onCancel}
      />,
    )
    const cancel = screen.getByText('取消')
    expect(document.activeElement).toBe(cancel)
    fireEvent.click(screen.getByText('确认'))
    expect(onConfirm).toHaveBeenCalledTimes(1)
    fireEvent.click(cancel)
    expect(onCancel).toHaveBeenCalledTimes(1)
  })
})
