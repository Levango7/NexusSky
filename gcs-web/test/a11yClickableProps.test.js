import { describe, it, expect, vi } from 'vitest'
import { clickableProps } from '../src/components/common/a11y.js'

// 非原生可点击行/卡片的键盘等价路径：Enter/Space 必须与鼠标点击等价，
// 其余键不得误触发；Space 还必须阻止页面滚动。
describe('clickableProps：可点击元素的可访问性属性', () => {
  it('给出 role=button 与 tabIndex=0', () => {
    const props = clickableProps(() => {})
    expect(props.role).toBe('button')
    expect(props.tabIndex).toBe(0)
  })

  it('Enter 触发动作并 preventDefault', () => {
    const handler = vi.fn()
    const e = { key: 'Enter', preventDefault: vi.fn() }

    clickableProps(handler).onKeyDown(e)

    expect(handler).toHaveBeenCalledWith(e)
    expect(e.preventDefault).toHaveBeenCalled()
  })

  it('Space 触发动作（与原生按钮一致）', () => {
    const handler = vi.fn()
    const e = { key: ' ', preventDefault: vi.fn() }

    clickableProps(handler).onKeyDown(e)

    expect(handler).toHaveBeenCalledWith(e)
    expect(e.preventDefault).toHaveBeenCalled()
  })

  it('其他按键不触发动作、不拦截默认行为', () => {
    const handler = vi.fn()
    const e = { key: 'a', preventDefault: vi.fn() }

    clickableProps(handler).onKeyDown(e)

    expect(handler).not.toHaveBeenCalled()
    expect(e.preventDefault).not.toHaveBeenCalled()
  })
})
