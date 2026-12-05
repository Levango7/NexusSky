/**
 * NexusSky 角色工作台信息架构（2026-12-05，IA-1）。
 *
 * 单一职责：把 `viewGroups.js` 的 46 个 `VIEW_LABELS` 键，逐个映射到
 * 「角色 + 层级（核心 / 扩展 / 冻结 / 管理）」。导航组件只从这里取展示顺序，
 * 不再自己判断“哪个视图属于谁”。
 *
 * 三条纪律：
 * 1. **不复制显示名**：标签仍只来自 `VIEW_LABELS`；本文件只加归属。
 * 2. **不漏不重**：`VIEW_HOME` 必须与 `VIEW_LABELS` 键集合一一对应；
 *    单测会逐个核对（新增视图没登记 ⇒ 红）。
 * 3. **角色不是权限**：产品角色只决定导航预设；后端 RBAC 仍是
 *    ADMIN / OPERATOR / OBSERVER，前端隐藏不是安全边界。
 */

import { VIEW_LABELS } from './viewGroups.js'

export const SHARED_ROLE = 'shared'
export const ADMIN_ROLE = 'admin'

/** 层级：核心 / 角色扩展 / 冻结（客户不可见）/ 管理（ADMIN） */
export const VIEW_TIER = {
  CORE: 'core',
  EXTENSION: 'extension',
  FROZEN: 'frozen',
  ADMIN: 'admin',
}

/** 四套角色工作台；`defaultView` 是切到该角色时的落点（待产品最终确认） */
export const WORKBENCH_ROLES = [
  { key: 'pilot', label: '飞手', defaultView: 'control' },
  { key: 'dispatch', label: '调度', defaultView: 'fleetops' },
  { key: 'command', label: '指挥', defaultView: 'emergency' },
  { key: 'analyst', label: '分析', defaultView: 'opsreport' },
]

/**
 * 46 个导航键的归属。顺序 = 各角色页签 / 「更多」的展示顺序。
 *
 * - core：滩头核心 15（共享仪表盘 1 + 飞手 4 + 调度 5 + 指挥 3 + 分析 2）
 * - extension：角色内「更多」，不在首屏
 * - frozen：冻结能力，客户构建不渲染（演示/研发模式除外）
 * - admin：仅 ADMIN
 */
export const VIEW_HOME = {
  dashboard: { role: SHARED_ROLE, tier: VIEW_TIER.CORE },

  control: { role: 'pilot', tier: VIEW_TIER.CORE },
  geofence: { role: 'pilot', tier: VIEW_TIER.CORE },
  weather: { role: 'pilot', tier: VIEW_TIER.CORE },
  linkquality: { role: 'pilot', tier: VIEW_TIER.CORE },
  scene3d: { role: 'pilot', tier: VIEW_TIER.EXTENSION },
  tracking: { role: 'pilot', tier: VIEW_TIER.EXTENSION },
  dronelock: { role: 'pilot', tier: VIEW_TIER.EXTENSION },
  health: { role: 'pilot', tier: VIEW_TIER.EXTENSION },
  trajectory3d: { role: 'pilot', tier: VIEW_TIER.EXTENSION },
  formation: { role: 'pilot', tier: VIEW_TIER.FROZEN },
  show: { role: 'pilot', tier: VIEW_TIER.FROZEN },
  hardware: { role: 'pilot', tier: VIEW_TIER.FROZEN },

  fleetops: { role: 'dispatch', tier: VIEW_TIER.CORE },
  routetpl: { role: 'dispatch', tier: VIEW_TIER.CORE },
  inspection: { role: 'dispatch', tier: VIEW_TIER.CORE },
  defect: { role: 'dispatch', tier: VIEW_TIER.CORE },
  dock: { role: 'dispatch', tier: VIEW_TIER.CORE },
  mapping: { role: 'dispatch', tier: VIEW_TIER.EXTENSION },
  thermal: { role: 'dispatch', tier: VIEW_TIER.FROZEN },
  terrain: { role: 'dispatch', tier: VIEW_TIER.FROZEN },
  spray: { role: 'dispatch', tier: VIEW_TIER.FROZEN },
  delivery: { role: 'dispatch', tier: VIEW_TIER.FROZEN },

  emergency: { role: 'command', tier: VIEW_TIER.CORE },
  unifiedcmd: { role: 'command', tier: VIEW_TIER.CORE },
  mesh: { role: 'command', tier: VIEW_TIER.CORE },
  celltower: { role: 'command', tier: VIEW_TIER.EXTENSION },
  satlink: { role: 'command', tier: VIEW_TIER.EXTENSION },
  surveillance: { role: 'command', tier: VIEW_TIER.EXTENSION },
  alarm: { role: 'command', tier: VIEW_TIER.EXTENSION },
  roc: { role: 'command', tier: VIEW_TIER.EXTENSION },
  sensing: { role: 'command', tier: VIEW_TIER.EXTENSION },
  autodispatch: { role: 'command', tier: VIEW_TIER.EXTENSION },
  scenariolib: { role: 'command', tier: VIEW_TIER.EXTENSION },
  scenarioreg: { role: 'command', tier: VIEW_TIER.EXTENSION },
  commadapt: { role: 'command', tier: VIEW_TIER.EXTENSION },
  voicecmd: { role: 'command', tier: VIEW_TIER.EXTENSION },
  disastercomm: { role: 'command', tier: VIEW_TIER.EXTENSION },
  videofusion: { role: 'command', tier: VIEW_TIER.FROZEN },
  aidecision: { role: 'command', tier: VIEW_TIER.FROZEN },
  citytwin: { role: 'command', tier: VIEW_TIER.FROZEN },

  opsreport: { role: 'analyst', tier: VIEW_TIER.CORE },
  cveval: { role: 'analyst', tier: VIEW_TIER.CORE },
  rid: { role: 'analyst', tier: VIEW_TIER.EXTENSION },

  tenants: { role: ADMIN_ROLE, tier: VIEW_TIER.ADMIN },
  users: { role: ADMIN_ROLE, tier: VIEW_TIER.ADMIN },
}

/** 全部已登记 key（纯数据，供单测/开发期核对） */
export const ALL_VIEW_KEYS = Object.freeze(Object.keys(VIEW_HOME))

/** 核心视图 keys（共享 1 + 飞手 4 + 调度 5 + 指挥 3 + 分析 2 = 15） */
export const CORE_VIEW_KEYS = Object.freeze(
  Object.keys(VIEW_HOME).filter((v) => VIEW_HOME[v].tier === VIEW_TIER.CORE),
)

/** 某个角色的核心页签：共享仪表盘在最前，其余按 `VIEW_HOME` 登记顺序 */
export function coreViewsFor(role) {
  if (role === ADMIN_ROLE) return []
  return [
    ...CORE_VIEW_KEYS.filter((v) => VIEW_HOME[v].role === SHARED_ROLE),
    ...CORE_VIEW_KEYS.filter((v) => VIEW_HOME[v].role === role),
  ]
}

/** 某个角色的「更多」视图 */
export function extensionViewsFor(role) {
  if (role === ADMIN_ROLE) return []
  return ALL_VIEW_KEYS.filter(
    (v) => VIEW_HOME[v].role === role && VIEW_HOME[v].tier === VIEW_TIER.EXTENSION,
  )
}

/** 冻结视图：客户导航不渲染（演示/研发模式由调用方决定是否放行） */
export function frozenViews() {
  return ALL_VIEW_KEYS.filter((v) => VIEW_HOME[v].tier === VIEW_TIER.FROZEN)
}

/** ADMIN 管理视图 */
export function adminViews() {
  return ALL_VIEW_KEYS.filter((v) => VIEW_HOME[v].tier === VIEW_TIER.ADMIN)
}

/** 某个 key 的归属；未知 key 返回 null（开发期应立刻发现） */
export function homeOf(view) {
  return VIEW_HOME[view] ?? null
}

export function roleOf(view) {
  return homeOf(view)?.role ?? null
}

export function tierOf(view) {
  return homeOf(view)?.tier ?? null
}

export function isCoreView(view) {
  return tierOf(view) === VIEW_TIER.CORE
}

export function isFrozenView(view) {
  return tierOf(view) === VIEW_TIER.FROZEN
}

export function isAdminView(view) {
  return tierOf(view) === VIEW_TIER.ADMIN
}

/** 角色默认落点；未知角色回退到调度 */
export function defaultViewFor(role) {
  const found = WORKBENCH_ROLES.find((r) => r.key === role)
  return found ? found.defaultView : 'fleetops'
}

/**
 * 角色落点：优先角色默认页，其次按核心页顺序取第一个当前可用的页。
 *
 * 为什么需要：预算档位（丐版/千元级）会隐藏部分面板。若角色默认页恰好被隐藏，
 * 只回落 `defaultViewFor` 会把 view 反复设成同一个不可用页（预算过滤 effect 与
 * 视图不变，界面停在空面板）。`isAvailable` 由调用方注入，本文件不依赖 API 层。
 */
export function firstAvailableViewFor(role, isAvailable = () => true) {
  const preferred = defaultViewFor(role)
  if (isViewInRole(preferred, role) && isAvailable(preferred)) return preferred
  return coreViewsFor(role).find(isAvailable) ?? preferred
}

/**
 * 某个 key 是否属于该角色的客户导航（核心或扩展）。共享仪表盘对所有角色可见；
 * 冻结 / 管理不算；未知 key 不算。
 */
export function isViewInRole(view, role) {
  const home = homeOf(view)
  if (!home) return false
  if (home.role === SHARED_ROLE) return true
  if (home.role !== role) return false
  return home.tier === VIEW_TIER.CORE || home.tier === VIEW_TIER.EXTENSION
}

/**
 * 深链兜底：当前 view 不属于该角色时，返回该角色默认视图；否则原样返回。
 * 冻结 / 管理视图也会被兜到默认视图（客户构建不得停留在冻结页）。
 */
export function viewForRole(view, role) {
  return isViewInRole(view, role) ? view : defaultViewFor(role)
}

/** 给导航用的标签；不复制显示名，只做一次防御性查询 */
export function labelOf(view) {
  return VIEW_LABELS[view] ?? view
}

export const ROLE_LABEL = Object.freeze(
  Object.fromEntries(WORKBENCH_ROLES.map((r) => [r.key, r.label])),
)
