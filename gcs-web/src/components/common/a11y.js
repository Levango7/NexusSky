/**
 * 非原生可点击元素的可访问性属性。
 *
 * 面板里大量「整行/整卡片可点」的交互，历史上是裸 `<div onClick>`：鼠标能用，
 * 键盘完全进不去。这个 helper 统一补三件事：
 *  - role="button"：让辅助技术知道这是可操作控件；
 *  - tabIndex=0：进 Tab 顺序；
 *  - Enter/Space 触发：与原生按钮一致（并阻止 Space 滚动页面）。
 *
 * 不负责样式；焦点环由 styles.css 的 `[role='button']:focus-visible` 统一提供。
 *
 * @param {(event: import('react').SyntheticEvent) => void} handler 点击/按键动作
 */
export function clickableProps(handler) {
  return {
    role: 'button',
    tabIndex: 0,
    onClick: handler,
    onKeyDown: (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault()
        handler(e)
      }
    },
  }
}
