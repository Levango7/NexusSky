import React, { useState, useEffect, useCallback, useRef } from 'react'
import { clickableProps } from './common/a11y'
import {
  getDroneHealth,
  getFleetHealth,
  getDroneHealthHistory,
  getHealthWarnings,
  listMaintenanceRecords,
  createMaintenanceRecord,
  getMaintenancePredictions,
  getMaintenanceSchedule,
} from '../api.js'
import { toArray, pick, fmtTime, POLL_MS } from '../utils/panelUtils.js'

// 健康管理面板（P1）
// 机队健康总览 + 单机健康详情 + 健康告警 + 预测性维护 + 维护记录 + 维护计划
// 风格与 TrackingPanel / GeofencePanel 一致：卡片布局 + 内联 CSS + CSS 变量
// 轮询间隔 5s；AbortController 竞态守卫
// 经验来源：2026-09-16-useeffect-fetch-abortcontroller-race-guard（AbortController 竞态守卫）


// 7 部件名称
const COMPONENTS = [
  { key: 'BATTERY', label: '电池' },
  { key: 'MOTOR', label: '电机' },
  { key: 'VIBRATION', label: '振动' },
  { key: 'TEMPERATURE', label: '温度' },
  { key: 'COMMUNICATION', label: '通信' },
  { key: 'IMU', label: 'IMU' },
  { key: 'GPS', label: 'GPS' },
]

// 维护类型：照抄后端 MaintenanceRecord.MaintenanceType 的四个取值
const MAINTENANCE_TYPE_LABEL = {
  REPLACE: '更换',
  REPAIR: '维修',
  CALIBRATE: '校准',
  INSPECT: '检查',
}

// 维护状态：照抄后端 MaintenanceRecord.Status
const STATUS_COLOR = {
  SCHEDULED: 'var(--cyan)',
  IN_PROGRESS: 'var(--warn)',
  COMPLETED: 'var(--ok)',
}

const componentLabel = (type) =>
  (COMPONENTS.find((c) => c.key === type) || {}).label || type || '--'
const maintenanceTypeLabel = (type) => MAINTENANCE_TYPE_LABEL[type] || type || '--'

/**
 * 后端 scheduledDate / completedDate 是 LocalDate（Spring Boot 默认序列化成 "YYYY-MM-DD"）。
 * 纯日期原样显示：交给 Date.parse 会按 UTC 零点解析，再经 toLocaleString 就带出
 * 「08:00:00」这种并不存在的时间（东八区），西半球时区还会显示成前一天。
 */
function fmtDate(v) {
  if (v == null || v === '') return '--'
  if (typeof v === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(v)) return v
  return fmtTime(v)
}

// 健康评分 → 颜色
function scoreColor(score) {
  if (score == null) return 'var(--dim-2)'
  const n = Number(score)
  if (isNaN(n)) return 'var(--dim-2)'
  // 兼容 0-1 和 0-100
  const pct = n <= 1 ? n * 100 : n
  if (pct >= 80) return 'var(--ok)'
  if (pct >= 60) return 'var(--warn)'
  return 'var(--crit)'
}

function fmtScore(score) {
  if (score == null) return '--'
  const n = Number(score)
  if (isNaN(n)) return '--'
  const pct = n <= 1 ? n * 100 : n
  return pct.toFixed(0)
}


// 告警级别 → 颜色
const WARNING_LEVEL = {
  CRITICAL: { color: 'var(--crit)', label: '严重' },
  HIGH: { color: 'var(--crit)', label: '高' },
  MEDIUM: { color: 'var(--warn)', label: '中' },
  LOW: { color: 'var(--dim)', label: '低' },
  INFO: { color: 'var(--cyan)', label: '信息' },
}

function warningMeta(l) {
  return WARNING_LEVEL[l] || { color: 'var(--dim)', label: l || '--' }
}

export default function HealthPanel() {
  // ---- 机队健康 ----
  const [fleetHealth, setFleetHealth] = useState([])
  // ---- 健康告警 ----
  const [warnings, setWarnings] = useState([])
  // ---- 维护记录 ----
  const [records, setRecords] = useState([])
  // ---- 预测性维护 ----
  const [predictions, setPredictions] = useState([])
  // ---- 维护计划 ----
  const [schedule, setSchedule] = useState([])

  const [formError, setFormError] = useState(null)

  // ---- 选中的无人机 ----
  const [selectedSysid, setSelectedSysid] = useState(null)
  const [droneDetail, setDroneDetail] = useState(null)
  // 单机健康历史（后端 GET /api/v1/health/{sysid}/history → List<HealthScore>）。
  // 取回后此前一直没有渲染点，已接在单机详情的「历史评分」区。
  const [droneHistory, setDroneHistory] = useState([])
  const [detailLoading, setDetailLoading] = useState(false)
  const detailAbortRef = useRef(null)

  // ---- 创建维护记录表单 ----
  // 字段名照后端 MaintenanceRecord（createRecord 必填 sysid / componentType / maintenanceType）。
  // 旧表单发的是 type / description / scheduledAt，与契约逐字段都对不上 ⇒ 每次提交必 400
  // 「componentType is required」，界面上的「创建维护记录」实际是坏的。
  const [createForm, setCreateForm] = useState({
    sysid: '',
    componentType: COMPONENTS[0].key,
    maintenanceType: 'INSPECT',
    scheduledDate: '',
    notes: '',
  })
  const [creating, setCreating] = useState(false)

  // ---- 轮询机队健康 + 告警 + 维护记录 + 预测 + 计划 ----
  useEffect(() => {
    const controller = new AbortController()
    let cancelled = false

    const load = async () => {
      if (controller.signal.aborted) return
      try {
        const [fleetData, warnData, recData, predData, schedData] = await Promise.all([
          getFleetHealth().catch(() => []),
          getHealthWarnings().catch(() => []),
          listMaintenanceRecords().catch(() => []),
          getMaintenancePredictions().catch(() => []),
          getMaintenanceSchedule().catch(() => []),
        ])
        if (cancelled || controller.signal.aborted) return
        setFleetHealth(toArray(fleetData, 'drones'))
        setWarnings(toArray(warnData, 'warnings'))
        setRecords(toArray(recData, 'records'))
        setPredictions(toArray(predData, 'predictions'))
        setSchedule(toArray(schedData, 'schedule'))
      } catch (e) {
        // 静默失败
      }
    }

    load()
    const timer = setInterval(load, POLL_MS)
    return () => {
      cancelled = true
      controller.abort()
      clearInterval(timer)
    }
  }, [])

  // ---- 选中无人机 → 加载详情 + 历史 ----
  useEffect(() => {
    if (selectedSysid == null) {
      setDroneDetail(null)
      setDroneHistory([])
      return
    }

    const controller = new AbortController()
    if (detailAbortRef.current) detailAbortRef.current.abort()
    detailAbortRef.current = controller

    let cancelled = false
    const load = async () => {
      setDetailLoading(true)
      try {
        const [detail, history] = await Promise.all([
          getDroneHealth(selectedSysid).catch(() => null),
          getDroneHealthHistory(selectedSysid).catch(() => []),
        ])
        if (cancelled || controller.signal.aborted) return
        setDroneDetail(detail)
        setDroneHistory(toArray(history, 'history'))
      } catch (e) {
        if (cancelled || controller.signal.aborted) return
      } finally {
        if (!cancelled && !controller.signal.aborted) setDetailLoading(false)
      }
    }
    load()

    return () => {
      cancelled = true
      controller.abort()
    }
  }, [selectedSysid])

  // ---- 创建维护记录 ----
  const handleCreateRecord = useCallback(async (e) => {
    if (e && e.preventDefault) e.preventDefault()
    setFormError(null)
    const sysid = Number(createForm.sysid)
    if (!Number.isFinite(sysid) || sysid <= 0) {
      setFormError('请输入有效的无人机 sysid')
      return
    }
    const payload = {
      sysid,
      componentType: createForm.componentType,
      maintenanceType: createForm.maintenanceType,
    }
    // 计划日期可空：不传时后端默认排到明天
    if (createForm.scheduledDate) payload.scheduledDate = createForm.scheduledDate
    const notes = createForm.notes.trim()
    if (notes) payload.notes = notes
    setCreating(true)
    try {
      await createMaintenanceRecord(payload)
      setCreateForm((prev) => ({ ...prev, sysid: '', scheduledDate: '', notes: '' }))
    } catch (e) {
      setFormError('创建维护记录失败：' + (e && e.message ? e.message : String(e)))
    } finally {
      setCreating(false)
    }
  }, [createForm])

  // ---- 派生：机队平均分 ----
  const fleetAvg = fleetHealth.length > 0
    ? fleetHealth.reduce((sum, d) => sum + (Number(pick(d, 'overallScore', 'score', 'healthScore')) || 0), 0) / fleetHealth.length
    : 0

  return (
    <div className="page">
      <h2 className="page-title">
        健康管理
        <span style={{ fontSize: 10, color: 'var(--dim)', marginLeft: 8 }}>
          机队 {fleetHealth.length} 架 · 告警 {warnings.length} · 维护 {records.length}
        </span>
      </h2>


      <div style={{ display: 'flex', gap: 12, flexWrap: 'wrap' }}>
        {/* ===== 左列：机队总览 + 健康告警 ===== */}
        <div style={{ flex: '1 1 420px', minWidth: 360, display: 'flex', flexDirection: 'column', gap: 8 }}>

          {/* 机队健康总览 */}
          <div style={{ ...cardStyle, padding: 0, overflow: 'hidden' }}>
            <div style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
              <span style={{ fontSize: 11, color: 'var(--dim)' }}>机队健康总览（{fleetHealth.length}）</span>
              <span style={{ fontSize: 9, color: 'var(--dim-2)' }}>
                平均分：<b style={{ color: scoreColor(fleetAvg) }}>{fmtScore(fleetAvg)}</b>
              </span>
            </div>
            <div style={{ maxHeight: 320, overflowY: 'auto' }}>
              {fleetHealth.length === 0 ? (
                <div className="empty-hint">暂无机队健康数据</div>
              ) : (
                fleetHealth.map((d, i) => {
                  const sysid = pick(d, 'sysid', 'id') ?? i
                  const score = pick(d, 'overallScore', 'score', 'healthScore')
                  const sc = scoreColor(score)
                  const isSel = sysid === selectedSysid
                  return (
                    <div
                      key={sysid}
                      {...clickableProps(() => {
                        const next = selectedSysid === sysid ? null : sysid
                        setSelectedSysid(next)
                        // 选中一架机 = 多半要为它建维护记录：把 sysid 带进表单，省一次手敲
                        setCreateForm((prev) => ({ ...prev, sysid: next == null ? '' : String(next) }))
                      })}
                      aria-pressed={isSel}
                      style={{
                        padding: '6px 10px', borderBottom: '1px solid var(--line-2)', cursor: 'pointer',
                        background: isSel ? 'var(--bg-3, var(--bg-1))' : 'transparent',
                        borderLeft: `3px solid ${sc}`,
                      }}
                    >
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                        <span style={{ fontSize: 11, fontWeight: 'bold', color: 'var(--text)' }}>#{sysid}</span>
                        <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
                          <span style={{ fontSize: 14, fontWeight: 'bold', color: sc, fontFamily: 'var(--mono)' }}>
                            {fmtScore(score)}
                          </span>
                          <span style={{ fontSize: 9, color: 'var(--dim-2)' }}>/100</span>
                        </div>
                      </div>
                      <div style={{ fontSize: 9, color: 'var(--dim-2)', marginTop: 2 }}>
                        {pick(d, 'status', 'healthStatus') || '--'}
                        {pick(d, 'lastCheck', 'lastCheckedAt') != null && ` · ${fmtTime(pick(d, 'lastCheck', 'lastCheckedAt'))}`}
                      </div>
                    </div>
                  )
                })
              )}
            </div>
          </div>

          {/* 健康告警 */}
          <div style={{ ...cardStyle, padding: 0, overflow: 'hidden' }}>
            <div style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', fontSize: 11, color: 'var(--dim)' }}>
              健康告警（{warnings.length}）
            </div>
            <div style={{ maxHeight: 240, overflowY: 'auto' }}>
              {warnings.length === 0 ? (
                <div className="empty-hint">暂无告警</div>
              ) : (
                warnings.map((w, i) => {
                  const wid = pick(w, 'id', 'warningId') ?? i
                  const lvl = pick(w, 'level', 'severity') || 'LOW'
                  const meta = warningMeta(lvl)
                  return (
                    <div key={wid} style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', borderLeft: `3px solid ${meta.color}` }}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                        <div style={{ display: 'flex', gap: 6, alignItems: 'center', flex: 1, minWidth: 0 }}>
                          <span style={{ fontSize: 11, color: 'var(--text)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', flex: 1 }}>
                            {pick(w, 'message', 'title', 'description') || '--'}
                          </span>
                        </div>
                        <span style={{ fontSize: 9, padding: '1px 5px', borderRadius: 2, border: `1px solid ${meta.color}`, color: meta.color, flexShrink: 0 }}>
                          {meta.label}
                        </span>
                      </div>
                      <div style={{ fontSize: 9, color: 'var(--dim-2)', marginTop: 2, display: 'flex', gap: 10, flexWrap: 'wrap' }}>
                        {pick(w, 'sysid') != null && <span>无人机：#{pick(w, 'sysid')}</span>}
                        {pick(w, 'component') != null && <span>部件：{pick(w, 'component')}</span>}
                        <span>{fmtTime(pick(w, 'timestamp', 'createdAt', 'triggeredAt'))}</span>
                      </div>
                    </div>
                  )
                })
              )}
            </div>
          </div>
        </div>

        {/* ===== 右列：单机详情 + 预测性维护 + 维护记录 + 维护计划 ===== */}
        <div style={{ flex: '1 1 420px', minWidth: 360, display: 'flex', flexDirection: 'column', gap: 8 }}>

          {/* 单机健康详情 */}
          {selectedSysid != null ? (
            <div style={{ ...cardStyle, padding: 10 }}>
              <div style={{ fontSize: 11, color: 'var(--text)', marginBottom: 8, borderBottom: '1px solid var(--line-2)', paddingBottom: 4, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                <span>单机健康 #{selectedSysid}</span>
                {detailLoading && <span style={{ fontSize: 9, color: 'var(--cyan)' }}>加载中…</span>}
              </div>
              {droneDetail ? (
                <div>
                  {/* 总分 */}
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8, padding: '4px 6px', background: 'var(--bg-1)', borderRadius: 3 }}>
                    <span style={{ fontSize: 10, color: 'var(--dim-2)' }}>总评分</span>
                    <span style={{ fontSize: 16, fontWeight: 'bold', color: scoreColor(pick(droneDetail, 'overallScore', 'score', 'healthScore')), fontFamily: 'var(--mono)' }}>
                      {fmtScore(pick(droneDetail, 'overallScore', 'score', 'healthScore'))}<span style={{ fontSize: 10, color: 'var(--dim-2)' }}>/100</span>
                    </span>
                  </div>
                  {/* 7 部件评分 */}
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
                    {COMPONENTS.map((c) => {
                      // key 必须先试 componentScores —— 后端 HealthScore 的字段就叫这个名字
                      // （private final Map<ComponentType, ComponentScore> componentScores，
                      //  普通 getter、无 @JsonProperty，所以 JSON 键是 componentScores）。
                      // 原先这里只找 'components' / 'componentHealth'，两个都对不上，
                      // 于是单机详情的「7 部件评分」永远是空的。
                      const compData = pick(droneDetail, 'componentScores', 'components', 'componentHealth') || {}
                      const compScore = typeof compData === 'object' ? pick(compData[c.key.toLowerCase()], 'score', 'value') ?? pick(compData[c.key], 'score', 'value') : null
                      const sc = scoreColor(compScore)
                      return (
                        <div key={c.key} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8, fontSize: 10, padding: '3px 0', borderBottom: '1px solid var(--line-2)' }}>
                          <span style={{ color: 'var(--dim-2)' }}>{c.label}</span>
                          <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
                            <span style={{ color: sc, fontWeight: 'bold', fontFamily: 'var(--mono)' }}>{fmtScore(compScore)}</span>
                            {/* 评分条 */}
                            <div style={{ width: 60, height: 4, background: 'var(--bg-1)', borderRadius: 2, overflow: 'hidden' }}>
                              <div style={{ width: `${Math.min(100, fmtScore(compScore) === '--' ? 0 : Number(fmtScore(compScore)))}%`, height: '100%', background: sc }} />
                            </div>
                          </div>
                        </div>
                      )
                    })}
                  </div>
                  {/* 历史评分：setDroneHistory 取回了真实数据，此前却没有任何渲染点 */}
                  <div style={{ marginTop: 8, borderTop: '1px solid var(--line-2)', paddingTop: 6 }}>
                    <div style={{ fontSize: 10, color: 'var(--dim-2)', marginBottom: 4 }}>
                      历史评分（{droneHistory.length}）
                    </div>
                    {droneHistory.length === 0 ? (
                      <div className="empty-hint">暂无历史评分</div>
                    ) : (
                      droneHistory.slice(-10).reverse().map((h, i) => {
                        const hs = pick(h, 'overallScore', 'score', 'healthScore')
                        const grade = pick(h, 'grade')
                        const ts = pick(h, 'timestamp', 'recordedAt', 'ts')
                        return (
                          <div
                            key={`h-${ts != null ? ts : i}`}
                            style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8, fontSize: 10, padding: '2px 0', borderBottom: '1px solid var(--line-2)' }}
                          >
                            <span style={{ color: 'var(--dim-2)', fontFamily: 'var(--mono)' }}>
                              {ts != null ? fmtTime(ts) : '--'}
                            </span>
                            <span style={{ color: scoreColor(hs), fontWeight: 'bold', fontFamily: 'var(--mono)' }}>
                              {fmtScore(hs)}{grade ? ` (${grade})` : ''}
                            </span>
                          </div>
                        )
                      })
                    )}
                  </div>
                </div>
              ) : (
                <div className="empty-hint">暂无健康数据</div>
              )}
            </div>
          ) : (
            <div style={{ ...cardStyle, padding: 20, textAlign: 'center' }}>
              <div className="empty-hint">← 选择左侧无人机查看详情</div>
            </div>
          )}

          {/* 预测性维护建议 */}
          <div style={{ ...cardStyle, padding: 0, overflow: 'hidden' }}>
            <div style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', fontSize: 11, color: 'var(--dim)' }}>
              预测性维护建议（{predictions.length}）
            </div>
            <div style={{ maxHeight: 180, overflowY: 'auto' }}>
              {predictions.length === 0 ? (
                <div className="empty-hint">暂无维护建议</div>
              ) : (
                predictions.map((p, i) => {
                  const pid = pick(p, 'id', 'predictionId') ?? i
                  const urgency = pick(p, 'urgency', 'priority') || 'LOW'
                  const meta = warningMeta(urgency)
                  return (
                    <div key={pid} style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', borderLeft: `3px solid ${meta.color}` }}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                        <span style={{ fontSize: 11, color: 'var(--text)' }}>
                          #{pick(p, 'sysid') || '--'} · {pick(p, 'component', 'type') || '--'}
                        </span>
                        <span style={{ fontSize: 9, padding: '1px 5px', borderRadius: 2, border: `1px solid ${meta.color}`, color: meta.color }}>{meta.label}</span>
                      </div>
                      <div style={{ fontSize: 9, color: 'var(--dim-2)', marginTop: 2 }}>
                        {pick(p, 'description', 'recommendation', 'message') || '--'}
                        {pick(p, 'estimatedTime', 'eta') != null && ` · 预计：${fmtTime(pick(p, 'estimatedTime', 'eta'))}`}
                      </div>
                    </div>
                  )
                })
              )}
            </div>
          </div>

          {/* 创建维护记录 */}
          <div style={{ ...cardStyle, padding: 10 }}>
            <div style={{ fontSize: 11, color: 'var(--text)', marginBottom: 8, borderBottom: '1px solid var(--line-2)', paddingBottom: 4 }}>
              创建维护记录
            </div>
            {formError && (
              <div style={{ color: 'var(--crit)', fontSize: 10, marginBottom: 6, padding: '3px 6px', background: 'var(--bg-1)', borderRadius: 3, border: '1px solid var(--crit)' }}>
                ⚠ {formError}
              </div>
            )}
            <form onSubmit={handleCreateRecord} style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
              <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
                <div style={{ flex: '0 0 90px' }}>
                  <label htmlFor="maint-sysid" style={labelStyle}>sysid</label>
                  <input id="maint-sysid" type="number" min="1" value={createForm.sysid} onChange={(e) => setCreateForm((p) => ({ ...p, sysid: e.target.value }))} style={inputStyle} placeholder="1" />
                </div>
                <div style={{ flex: '1 1 120px' }}>
                  <label htmlFor="maint-component" style={labelStyle}>部件</label>
                  <select id="maint-component" value={createForm.componentType} onChange={(e) => setCreateForm((p) => ({ ...p, componentType: e.target.value }))} style={inputStyle}>
                    {COMPONENTS.map((c) => (
                      <option key={c.key} value={c.key}>{c.label}</option>
                    ))}
                  </select>
                </div>
                <div style={{ flex: '1 1 120px' }}>
                  <label htmlFor="maint-type" style={labelStyle}>维护类型</label>
                  <select id="maint-type" value={createForm.maintenanceType} onChange={(e) => setCreateForm((p) => ({ ...p, maintenanceType: e.target.value }))} style={inputStyle}>
                    {Object.entries(MAINTENANCE_TYPE_LABEL).map(([key, label]) => (
                      <option key={key} value={key}>{label}</option>
                    ))}
                  </select>
                </div>
                <div style={{ flex: '1 1 150px' }}>
                  <label htmlFor="maint-date" style={labelStyle}>计划日期（可选）</label>
                  <input id="maint-date" type="date" value={createForm.scheduledDate} onChange={(e) => setCreateForm((p) => ({ ...p, scheduledDate: e.target.value }))} style={inputStyle} />
                </div>
              </div>
              <label htmlFor="maint-notes" style={labelStyle}>备注</label>
              <input id="maint-notes" type="text" value={createForm.notes} onChange={(e) => setCreateForm((p) => ({ ...p, notes: e.target.value }))} style={inputStyle} placeholder="维护备注（可选）" />
              <button type="submit" disabled={creating} style={{ ...miniBtnStyle, padding: '4px 12px', alignSelf: 'flex-start', color: 'var(--cyan)', borderColor: 'var(--cyan)', cursor: creating ? 'not-allowed' : 'pointer', opacity: creating ? 0.5 : 1 }}>
                {creating ? '创建中…' : '创建记录'}
              </button>
            </form>
          </div>

          {/* 维护记录 + 计划 */}
          <div style={{ ...cardStyle, padding: 0, overflow: 'hidden' }}>
            <div style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', fontSize: 11, color: 'var(--dim)' }}>
              维护记录（{records.length}）· 计划（{schedule.length}）
            </div>
            <div style={{ maxHeight: 240, overflowY: 'auto' }}>
              {records.length === 0 && schedule.length === 0 ? (
                <div className="empty-hint">暂无维护记录</div>
              ) : (
                <>
                  {/* 维护计划（按时间排序）*/}
                  {schedule.map((s, i) => {
                    const sid = pick(s, 'id', 'scheduleId') ?? i
                    return (
                      <div key={'s_' + sid} style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', borderLeft: '3px solid var(--cyan)' }}>
                        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                          <span style={{ fontSize: 11, color: 'var(--cyan)' }}>
                            #{pick(s, 'sysid') || '--'} · {componentLabel(pick(s, 'componentType'))} · {maintenanceTypeLabel(pick(s, 'maintenanceType'))}
                          </span>
                          <span style={{ fontSize: 9, color: 'var(--dim-2)' }}>{fmtDate(pick(s, 'scheduledDate', 'scheduledAt', 'time', 'date'))}</span>
                        </div>
                        {pick(s, 'notes', 'description', 'desc') != null && (
                          <div style={{ fontSize: 9, color: 'var(--dim-2)', marginTop: 2 }}>{pick(s, 'notes', 'description', 'desc')}</div>
                        )}
                      </div>
                    )
                  })}
                  {/* 维护记录 */}
                  {records.map((r, i) => {
                    const rid = pick(r, 'id', 'recordId') ?? i
                    const st = pick(r, 'status', 'state') || 'COMPLETED'
                    const stColor = STATUS_COLOR[st] || 'var(--dim)'
                    return (
                      <div key={'r_' + rid} style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', borderLeft: `3px solid ${stColor}` }}>
                        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                          <span style={{ fontSize: 11, color: 'var(--text)' }}>
                            #{pick(r, 'sysid') || '--'} · {componentLabel(pick(r, 'componentType'))} · {maintenanceTypeLabel(pick(r, 'maintenanceType'))}
                          </span>
                          <span style={{ fontSize: 9, padding: '1px 5px', borderRadius: 2, border: `1px solid ${stColor}`, color: stColor }}>{st}</span>
                        </div>
                        <div style={{ fontSize: 9, color: 'var(--dim-2)', marginTop: 2, display: 'flex', gap: 10, flexWrap: 'wrap' }}>
                          {pick(r, 'notes', 'description', 'desc') != null && <span>{pick(r, 'notes', 'description', 'desc')}</span>}
                          {pick(r, 'scheduledDate') != null && <span>计划 {fmtDate(pick(r, 'scheduledDate'))}</span>}
                          {pick(r, 'completedDate') != null && <span>完成 {fmtDate(pick(r, 'completedDate'))}</span>}
                        </div>
                      </div>
                    )
                  })}
                </>
              )}
            </div>
          </div>
        </div>
      </div>
    </div>
  )
}

// ===== 内联样式（与 TrackingPanel / GeofencePanel 保持一致）=====
const cardStyle = {
  background: 'var(--bg-2)',
  border: '1px solid var(--line-2)',
  borderRadius: 4,
  padding: '6px 10px',
}

const labelStyle = {
  display: 'block',
  fontSize: 10,
  color: 'var(--dim-2)',
  marginBottom: 2,
}

const miniBtnStyle = {
  fontSize: 10,
  padding: '2px 8px',
  cursor: 'pointer',
  border: '1px solid var(--line-2)',
  background: 'transparent',
  color: 'var(--dim)',
  borderRadius: 3,
}

const inputStyle = {
  width: '100%',
  padding: '4px 6px',
  fontSize: 11,
  fontFamily: 'var(--mono)',
  color: 'var(--text)',
  background: 'var(--bg-1)',
  border: '1px solid var(--line-2)',
  borderRadius: 3,
  outline: 'none',
  boxSizing: 'border-box',
}