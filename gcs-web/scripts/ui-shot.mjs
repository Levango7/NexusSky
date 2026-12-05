// ui-shot.mjs — 无头 Chrome 截图 GCS 各视图（UI 改动的视觉复核工具）
// 用法：cd gcs-web && UI_BASE=http://127.0.0.1:5300 node scripts/ui-shot.mjs [view1,view2,...]
// 与 scripts/ui-audit.mjs 成对：审计脚本给数值判据，这个留图供人工复核。
// 依赖：gcs-web/node_modules 的 playwright + 系统 Chrome（channel: 'chrome'）
// 顶栏已改四角色工作台：先切角色，核心页签直点；扩展点「更多」；管理点「管理」。
import { chromium } from 'playwright'
import { mkdirSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { VIEW_LABELS } from '../src/nav/viewGroups.js'
import {
  SHARED_ROLE,
  VIEW_TIER,
  isAdminView,
  isFrozenView,
  roleOf,
  tierOf,
} from '../src/nav/workbenchGroups.js'

const here = dirname(fileURLToPath(import.meta.url))
const BASE = process.env.UI_BASE || 'http://127.0.0.1:5300'
const OUT = process.env.UI_OUT || join(here, '..', 'shots')
const WIDTH = Number(process.env.UI_W || 1920)
const HEIGHT = Number(process.env.UI_H || 1080)

const views = (process.argv[2] || 'control').split(',').map((s) => s.trim()).filter(Boolean)
mkdirSync(OUT, { recursive: true })

// 假 JWT（三段结构，api.js 的格式校验只查形状）：绕过登录门看内页
// 假 JWT（三段结构）：api.js 的登录门只校验形状（三段非空），不验签名。
// 刻意用运行时拼装而非字面量：CI 的 Trivy secret 扫描按形态识别，
// 源码里的完整 JWT 字面量会被判成 jwt-token 泄漏（PR #22 实测误报 2 条）。
const b64url = (o) => Buffer.from(JSON.stringify(o)).toString('base64url')
const FAKE_TOKEN = `${b64url({ alg: 'HS256' })}.${b64url({ sub: 'admin', role: 'ADMIN' })}.uishot`
const FAKE_USER = { username: 'admin', role: 'ADMIN' }

const browser = await chromium.launch({ channel: 'chrome', headless: true })
const ctx = await browser.newContext({
  viewport: { width: WIDTH, height: HEIGHT },
  deviceScaleFactor: 1,
  colorScheme: 'dark',
  locale: 'zh-CN',
})
await ctx.addInitScript(
  ([t, u]) => {
    try {
      sessionStorage.setItem('nexus_auth_token', t)
      sessionStorage.setItem('nexus_current_user', JSON.stringify(u))
    } catch { /* 忽略 */ }
  },
  [FAKE_TOKEN, FAKE_USER],
)

const page = await ctx.newPage()
const errors = []
page.on('pageerror', (e) => errors.push(String(e)))

for (const view of views) {
  await page.goto(BASE + '/', { waitUntil: 'domcontentloaded' })
  // 等首轮设备轮询落地（轮询 2s 起步 + vite 首次编译延迟）：等到"云端 已连接"
  await page
    .waitForFunction(() => {
      const chips = [...document.querySelectorAll('.chip')]
      return chips.some((c) => c.textContent.includes('已连接'))
    }, { timeout: 20000 })
    .catch(() => console.warn('[shot] 等设备上线超时（继续截图）'))
  await page.waitForTimeout(1000) // 等遥测/图表渲染稳定

  try {
    const label = VIEW_LABELS[view]
    if (isFrozenView(view)) {
      console.warn(`[shot] ${view} 是冻结视图，客户构建不渲染，跳过`)
      continue
    }
    if (isAdminView(view)) {
      await page.getByRole('button', { name: /管理/ }).click({ timeout: 5000 })
      await page.getByRole('menuitem', { name: label, exact: true }).click({ timeout: 5000 })
    } else {
      const role = roleOf(view)
      if (role !== SHARED_ROLE) {
        await page.getByLabel('切换角色工作台').selectOption(role, { timeout: 5000 })
        await page.waitForTimeout(200)
      }
      if (tierOf(view) === VIEW_TIER.CORE) {
        await page.getByRole('button', { name: label, exact: true }).click({ timeout: 5000 })
      } else {
        await page.getByRole('button', { name: /更多/ }).click({ timeout: 5000 })
        await page.getByRole('menuitem', { name: label, exact: true }).click({ timeout: 5000 })
      }
    }
  } catch (e) {
    console.error(`[shot] 导航到「${VIEW_LABELS[view]}」失败：${e.message}`)
  }
  await page.waitForTimeout(1400)
  const file = join(OUT, `${view}.png`)
  await page.screenshot({ path: file })
  console.log(`[shot] ${view} -> ${file}`)
}

// 顶栏测量：高度 + 组按钮数 + 下拉是否溢出视口
const metrics = await page.evaluate(() => {
  const topbar = document.querySelector('.topbar')
  const groups = document.querySelector('.nav-groups')
  return {
    topbarH: topbar ? Math.round(topbar.getBoundingClientRect().height) : null,
    groupButtons: groups ? groups.querySelectorAll('.nav-group-btn').length : 0,
  }
})
console.log('[metrics]', JSON.stringify(metrics))
if (errors.length) console.log('[pageerrors]', errors.join(' | '))

await browser.close()
