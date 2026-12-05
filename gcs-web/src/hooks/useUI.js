import { useState, useEffect, useCallback } from 'react'
import { isPanelAvailable } from '../api.js'
import {
  ROLE_LABEL,
  WORKBENCH_ROLES,
  firstAvailableViewFor,
  homeOf,
  isAdminView,
  isFrozenView,
  isViewInRole,
  labelOf,
  roleOf,
} from '../nav/workbenchGroups.js'

// 视图标签 -> 预算面板名称映射（用于丐版模式下隐藏不可用面板）
// 经验来源：2026-09-17-react-mount-existing-components-export-signature-dialog-wrap
export const VIEW_PANEL_MAP = {
  dashboard: 'status',     // 仪表盘/状态（百元级可用）
  scene3d: 'mission',      // 3D 视图归入千元级（依赖航点/地图渲染）
  control: 'telemetry',    // 主操控视图（百元级可用，含地图+遥测+航拍）
  formation: 'formation',  // 编队（千元级可用）
  spray: 'mission',        // 喷洒属于任务范畴（千元级可用）
  hardware: 'opticalflow', // 硬件抽象含光流/红外（进阶版可用）
  mesh: 'mesh',            // Mesh 拓扑（千元级可用）
  celltower: 'mesh',       // 基站属于 mesh 通信（千元级可用）
  satlink: 'mesh',         // 星地中继属于通信（千元级可用）
  terrain: 'mission',      // 地形属于任务规划（千元级可用）
  emergency: 'emergency',  // 应急编排（千元级可用）
  surveillance: 'surveillance', // 安防监控（千元级以上可用，独立面板）
  alarm: 'emergency',      // 报警联动归入应急范畴（千元级可用）
  tracking: 'mission',     // 飞行追踪/遗失查找归入任务范畴（千元级可用）
  geofence: 'mission',     // 电子围栏归入任务范畴（千元级可用）
  rid: 'mission',          // RID 运行识别归入任务范畴（千元级可用，合规）
  cveval: 'mission',       // CV 智能识别评测归入任务范畴（千元级可用）
  defect: 'mission',       // 缺陷报告与工单闭环归入任务范畴（千元级可用，F4）
  routetpl: 'mission',     // 行业航线模板归入任务范畴（千元级可用，F3）
  opsreport: 'mission',    // 运营报表归入任务范畴（千元级可用，E6；fleet 键不在档位清单会致丐版误隐藏）
  roc: 'emergency',      // ROC 一控多机席位归入应急范畴（千元级可用，E1——警情驱动对表 1+7+N）
  sensing: 'emergency',    // 侦测态势归入应急范畴（千元级可用，E2/E4——反制侦测+5G-A 通感）
  dock: 'dock',            // 机巢管控独立面板（千元级可用，无人值守）
  dronelock: 'status',     // 远程锁机归入状态管理（百元级可用）
  autodispatch: 'emergency', // 自动出警归入应急范畴（千元级可用）
  scenariolib: 'emergency', // 场景库归入应急范畴（千元级可用）
  inspection: 'mission',   // 智能巡检归入任务范畴（千元级可用）
  health: 'status',        // 健康管理归入状态管理（百元级可用）
  commadapt: 'mesh',       // 通信自适应归入通信范畴（千元级可用）
  mapping: 'mission',      // 航拍测绘归入任务范畴（千元级可用）
  voicecmd: 'emergency',   // 语音指挥归入应急范畴（千元级可用）
  citytwin: 'emergency',   // 数字孪生归入应急范畴（千元级可用）
  delivery: 'mission',     // 物流配送归入任务范畴（千元级可用）
  show: 'formation',       // 编队表演归入编队范畴（千元级可用）
  disastercomm: 'mesh',    // 灾害通信归入通信范畴（千元级可用）
  unifiedcmd: 'unifiedcmd',  // 空地指挥独立面板（千元级可用）
  videofusion: 'videofusion', // 视频融合独立面板（千元级可用）
  thermal: 'thermal',         // 热成像叠加（进阶版可用）
  weather: 'mission',         // 气象图层归入任务范畴（千元级可用）
  linkquality: 'mesh',        // 链路质量归入通信范畴（千元级可用）
  trajectory3d: 'mission',    // 3D轨迹增强归入任务范畴（千元级可用）
  fleetops: 'status',      // 机队协同是工作台入口，归状态层（各档位可用）
  aidecision: 'emergency', // AI 决策冻结项，仅演示模式
  scenarioreg: 'emergency', // 场景注册表归应急编排
  tenants: 'status',       // 租户管理归入状态管理（百元级可用）
  users: 'status',         // 用户管理归入状态管理（百元级可用）
}

/**
 * UI 状态管理 hook
 * 管理 view、now（时钟）、mobileRail、budgetMode 状态
 * 包含时钟 effect 和丐版模式切换后自动回退视图的 effect
 */

// 视图持久化：刷新/断线重连后回到上次的作业面（操作员常驻某个视图，
// 每次回落到"操控"是干扰）。脏值由下面的"不可用即回退" effect 兜住。
const VIEW_STORE_KEY = 'nexus_last_view'
/** 角色持久化：四个产品角色是任务预设，不是 RBAC；存的是上一次使用的工作台 */
const ROLE_STORE_KEY = 'nexus_last_role'
const ROLE_KEYS = new Set(WORKBENCH_ROLES.map((r) => r.key))

function readView() {
  try {
    return localStorage.getItem(VIEW_STORE_KEY) || 'control'
  } catch {
    return 'control'
  }
}

/**
 * 初始角色：优先跟随已持久化的视图（视图是“用户最后在哪”，比角色更可信）；
 * 共享视图（dashboard）没有角色归属，退回上次角色；都没有则用调度。
 */
function readRole(view) {
  const fromView = roleOf(view)
  if (ROLE_KEYS.has(fromView)) return fromView
  try {
    const stored = localStorage.getItem(ROLE_STORE_KEY)
    if (ROLE_KEYS.has(stored)) return stored
  } catch { /* localStorage 不可用时静默降级 */ }
  return 'dispatch'
}

/** 旧深链 `?view=xxx`；空值与解析失败都按“没有深链”处理。 */
function readDeepLink() {
  try {
    const raw = new URLSearchParams(window.location.search).get('view')
    return raw && raw.trim() ? raw.trim().slice(0, 40) : null
  } catch {
    return null
  }
}

/**
 * 首屏状态：深链优先于本地持久化。
 * - 合法视图：直接使用，角色跟随视图的主人（共享视图退回上次角色）。
 * - 冻结视图：客户构建不渲染，落到该角色默认页并给诚实提示（不静默跳转）。
 * - 未知视图：落到持久化视图并提示链接失效。
 */
function resolveInitialState() {
  const requested = readDeepLink()
  const roleName = (role) => ROLE_LABEL[role] ?? '默认'

  if (requested && !homeOf(requested)) {
    const view = readView()
    const role = readRole(view)
    return {
      view,
      role,
      notice: {
        kind: 'unknown',
        view: requested,
        message: `链接中的视图「${requested}」不存在或已下线；已返回${roleName(role)}工作台。`,
      },
    }
  }
  if (requested && isFrozenView(requested)) {
    const role = ROLE_KEYS.has(roleOf(requested)) ? roleOf(requested) : 'dispatch'
    return {
      view: firstAvailableViewFor(role),
      role,
      notice: {
        kind: 'frozen',
        view: requested,
        message: `「${labelOf(requested)}」是演示/研发能力，未包含在当前试点版本；已返回${roleName(role)}工作台。`,
      },
    }
  }
  if (requested) {
    return { view: requested, role: readRole(requested), notice: null }
  }
  const view = readView()
  return { view, role: readRole(view), notice: null }
}

export default function useUI() {
  const [initial] = useState(resolveInitialState)
  const [now, setNow] = useState(Date.now())
  const [view, setViewState] = useState(initial.view)
  const [role, setRoleState] = useState(initial.role)
  const [viewNotice, setViewNotice] = useState(initial.notice)
  const [mobileRail, setMobileRail] = useState(null) // null | 'left' | 'right'
  const [budgetMode, setBudgetMode] = useState(null) // null=完整版 | 'toy' | 'standard' | 'advanced' | 'emergency-toy' | 'emergency-standard'

  const setView = useCallback((v) => {
    setViewState(v)
    setViewNotice(null)
    try {
      localStorage.setItem(VIEW_STORE_KEY, v)
    } catch { /* localStorage 不可用时静默降级 */ }
  }, [])

  /**
   * 切角色：当前视图不属于新角色时，落到该角色默认页；共享仪表盘/管理视图保持。
   * 角色只改导航预设，不做权限判断（后端 RBAC 是最终防线）。
   */
  const setRole = useCallback(
    (next) => {
      if (!ROLE_KEYS.has(next) || next === role) return
      setRoleState(next)
      setViewNotice(null)
      try {
        localStorage.setItem(ROLE_STORE_KEY, next)
      } catch { /* localStorage 不可用时静默降级 */ }
      if (!isViewInRole(view, next)) {
        setView(
          firstAvailableViewFor(next, (v) => isPanelAvailable(VIEW_PANEL_MAP[v], budgetMode)),
        )
      }
    },
    [role, view, budgetMode, setView],
  )

  // 时钟
  useEffect(() => {
    const t = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(t)
  }, [])

  // 丐版模式切换 / 角色与视图不匹配 / 冻结视图：回退到该角色默认视图。
  // 管理视图只对 ADMIN 渲染，由 App 与后端守；这里不因角色不匹配把它踢走。
  useEffect(() => {
    if (isAdminView(view)) return
    if (!isViewInRole(view, role) || !isPanelAvailable(VIEW_PANEL_MAP[view], budgetMode)) {
      setView(
        firstAvailableViewFor(role, (v) => isPanelAvailable(VIEW_PANEL_MAP[v], budgetMode)),
      )
    }
  }, [budgetMode, role, view, setView])

  return {
    view,
    setView,
    role,
    setRole,
    viewNotice,
    dismissViewNotice: () => setViewNotice(null),
    now,
    mobileRail,
    setMobileRail,
    budgetMode,
    setBudgetMode,
  }
}