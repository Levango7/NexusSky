import { useState, useRef, useCallback, useEffect } from 'react'
import { api } from '../api.js'
import { mergeTrack, MAX_TRACK_POINTS } from '../utils/trackMerge.js'

/**
 * 无人机数据管理 hook
 * 管理 drones、selectedSysid、telemetry、track、apiOk 状态
 * 包含指数退避轮询和遥测加载逻辑
 *
 * 经验来源：2026-09-19-settimeout-recursive-send-chain-unmount-cleanup（递归 setTimeout + cleanup）
 * 经验来源：2026-09-13-yjs-multi-provider-destroy-order（effect 依赖与 ref 解耦模式）
 */
export default function useDrones() {
  const [drones, setDrones] = useState([])
  const [selectedSysid, setSelectedSysid] = useState(null)
  const [telemetry, setTelemetry] = useState(null)
  const [track, setTrack] = useState([])
  const [apiOk, setApiOk] = useState(false)

  // 用 ref 跟踪 selectedSysid，使 WebSocket onmessage 能读取最新值而无需重连
  const selectedSysidRef = useRef(selectedSysid)
  selectedSysidRef.current = selectedSysid
  // 用 ref 跟踪 apiOk，使指数退避 effect 能读取最新值
  const apiOkRef = useRef(false)
  apiOkRef.current = apiOk
  // 遥测请求序号：切换无人机时先发 A 后发 B，A 的迟到响应可能晚于 B 返回。
  // 只允许最新一次请求写 telemetry/track，避免地图显示 B、遥测却来自 A。
  const telemetryRequestRef = useRef(0)
  const telemetryLoadedSysidRef = useRef(null)

  const refreshDrones = useCallback(async () => {
    try {
      const list = await api.listDrones()
      setDrones(list)
      setApiOk(true)
      if (list.length > 0 && !list.some((d) => d.sysid === selectedSysid)) {
        setSelectedSysid(list[0].sysid)
      }
    } catch (e) {
      setApiOk(false)
    }
  }, [selectedSysid])

  const loadTelemetry = useCallback(async (sysid) => {
    // 请求在途时选中机被切走 ⇒ 本次结果已过期，晚到的旧机遥测/轨迹不得盖到新机上
    // （快速连点两台机时，先发后至的那台会把地图与遥测面板切成它的数据）。
    // 判据是「现在选中的是另一台」而非「现在选中的不是它」：未选中（null）时没有
    // 更新的选择可被覆盖，直接调用 loadTelemetry 的用法也不该被静默丢弃。
    const isStale = () => selectedSysidRef.current != null && selectedSysidRef.current !== sysid
    // 换机时立即清掉上一架的数据，而不是等网络返回——否则等待窗口内
    // 选中项是 B、地图与 HUD 却仍显示 A。同一架的手动刷新不清屏。
    const requestId = ++telemetryRequestRef.current
    if (telemetryLoadedSysidRef.current !== sysid) {
      telemetryLoadedSysidRef.current = sysid
      setTelemetry(null)
      setTrack([])
    }
    try {
      const [t, tr] = await Promise.all([api.getTelemetry(sysid), api.getTrack(sysid)])
      if (isStale() || requestId !== telemetryRequestRef.current) return
      setTelemetry(t)
      setTrack(Array.isArray(tr) ? tr : [])
    } catch (e) {
      if (isStale() || requestId !== telemetryRequestRef.current) return
      setTelemetry(null)
      setTrack([])
    }

    // 再叠一层**库内当日历史**。为什么必须叠：`/drones/{sysid}/track` 吃的是后端
    // FlightTrackStore 的有界内存窗口，后端重启后那里只剩 loadLastKnownPositions()
    // 塞回的 1 个最后已知点，地图上的历史折线就没了；而 `/flightlog/track?day=`
    // 从 flight_log 出当天整条轨迹，不受重启影响（该端点早已存在，前端一直没用）。
    // 传 limit=MAX_TRACK_POINTS：mergeTrack 本来就把合并结果截到最新 1500 点，
    // 多拉的历史点只会被丢掉。最终可见输出与"拉全天再截断"逐点等价
    // （比第 1500 新的点才可能进窗口，更旧的怎么算都进不来），但单机单日从
    // 8.6 万点降到 1500 点。法证/导出仍可不传 limit 拿整天。
    // 单开一个 try：历史不可用只该少一段历史，不该把刚拿到的实时轨迹抹成空。
    try {
      const stored = await api.getDayTrack(sysid, undefined, MAX_TRACK_POINTS)
      if (isStale() || requestId !== telemetryRequestRef.current) return
      setTrack((prev) => mergeTrack(prev, stored))
    } catch (e) {
      // flight_log 未开库 / 查询失败：保留实时轨迹，本函数不额外报错
    }
  }, [])

  /**
   * 追加一个实时航迹点（由 useWebSocket 的帧合并刷新调用）。
   * <p>
   * 为什么需要它：主地图的 track 此前只在"切换选中机"时从后端 GET 一次，飞行中
   * 再没有数据源——实时飞行的折线是**静止的**，与产品预期"实时轨迹增长"不符。
   * WS 面本来就在收这些帧（multiTracks 一直在长），只是没写回 track。
   *
   * <p>去重：同一时间戳的点直接忽略（flush 重入 / 后端重发保护）。
   */
  const appendTrackPoint = useCallback((point) => {
    if (!point || point.lat == null || point.lon == null) return
    setTrack((prev) => {
      if (prev.length > 0 && prev[prev.length - 1].ts === point.ts) return prev
      const next = [...prev, point]
      // 与后端 track 的窗口一致：只保留最近 MAX_TRACK_POINTS 个点
      return next.length > MAX_TRACK_POINTS ? next.slice(next.length - MAX_TRACK_POINTS) : next
    })
  }, [])

  // refreshDrones 轮询：正常 2s，API 离线时指数退避（2→4→8→16→30s）
  const BACKOFF_STEPS = [2000, 4000, 8000, 16000, 30000]
  useEffect(() => {
    let timer = null
    let backoffIndex = 0
    // 卸载（登出/令牌过期）时若有一次轮询在途，cleanup 只清得掉当前定时器；请求回来后
    // 旧代码照样再排下一轮 ⇒ 僵尸轮询在登录页后面继续打 401。请求落地后先看是否已卸载。
    let cancelled = false

    const poll = async () => {
      await refreshDrones()
      if (cancelled) return
      // 通过 ref 读取最新 apiOk 状态，避免闭包捕获旧值
      if (!apiOkRef.current) {
        backoffIndex = Math.min(backoffIndex + 1, BACKOFF_STEPS.length - 1)
      } else {
        backoffIndex = 0
      }
      timer = setTimeout(poll, BACKOFF_STEPS[backoffIndex])
    }

    timer = setTimeout(poll, BACKOFF_STEPS[0])
    return () => {
      cancelled = true
      clearTimeout(timer)
    }
  }, [refreshDrones])

  useEffect(() => {
    if (selectedSysid != null) loadTelemetry(selectedSysid)
  }, [selectedSysid, loadTelemetry])

  return {
    drones,
    selectedSysid,
    setSelectedSysid,
    telemetry,
    setTelemetry,
    track,
    setTrack,
    apiOk,
    selectedSysidRef,
    refreshDrones,
    loadTelemetry,
    appendTrackPoint,
  }
}
