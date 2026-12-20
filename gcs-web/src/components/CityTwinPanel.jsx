import React, { useState, useEffect, useCallback } from 'react'
import {
  listCityModels,
  getCitySituation,
  createCitySimulation,
  getCitySimulation,

  createCityMarker,
  listCityMarkers,
} from '../api.js'
import { POLL_MS, fmtTime, pick, cardStyle, labelStyle, miniBtnStyle, modalInputStyle } from '../utils/panelUtils.js'
import { normalizeTwinState, twinSyncFreshness } from '../utils/twinSync.js'
import { fmtBattery } from '../utils/battery.js'

// P3 数字孪生城市面板
// 城市模型管理 + 实时态势 + 灾害模拟 + 态势标绘 + M13 每机实时孪生同步
// 风格与 TrackingPanel / GeofencePanel 一致


// 灾害类型
const DISASTER_TYPES = [
  { key: 'FLOOD', label: '洪水' },
  { key: 'FIRE', label: '火灾' },
  { key: 'EARTHQUAKE', label: '地震' },
  { key: 'EVACUATION', label: '疏散' },
]

// 灾害类型 → 额外必填参数
const DISASTER_EXTRA_PARAMS = {
  FLOOD: [{ key: 'depthM', label: '水深（米）', placeholder: '如：2.5' }],
  FIRE: [{ key: 'windSpeed', label: '风速（m/s）', placeholder: '如：5' }],
  EARTHQUAKE: [{ key: 'magnitude', label: '震级', placeholder: '如：6.5' }],
  EVACUATION: [],
}

// 需要 durationMin 的灾害类型
const TYPES_REQUIRING_DURATION = ['FLOOD', 'FIRE', 'EARTHQUAKE']

// 模拟状态 → 颜色 / 标签
const SIM_STATUS_META = {
  CREATED: { color: 'var(--dim)', label: '已创建' },
  RUNNING: { color: 'var(--warn)', label: '运行中' },
  COMPLETED: { color: 'var(--ok)', label: '已完成' },
  FAILED: { color: 'var(--crit)', label: '失败' },
  ABORTED: { color: 'var(--dim)', label: '已中止' },
}

// 标绘类型 → 颜色 / 标签
// 标绘类型：照抄后端 SituationMarker.MarkerType（POINT/LINE/POLYGON/CIRCLE/TEXT）。
// 旧键 ROUTE / AREA 不是枚举值，选到即 400（Cannot deserialize value of type MarkerType）。
const MARKER_TYPE_META = {
  POINT: { color: 'var(--cyan)', label: '点' },
  LINE: { color: 'var(--ok)', label: '线' },
  POLYGON: { color: 'var(--warn)', label: '多边形' },
  CIRCLE: { color: 'var(--ok)', label: '圆' },
  TEXT: { color: 'var(--dim)', label: '文字' },
}


export default function CityTwinPanel({ twinStates }) {
  // ---- M13 每机孪生同步（WS "twin-state-sync" 帧，App 注入）----
  // twinStates 形状 { [sysid]: rawFrameData }，此处只做归一化 + 排序展示。
  const twinRows = Object.entries(twinStates || {})
    .map(([, raw]) => normalizeTwinState(raw, raw.receivedAt))
    .filter(Boolean)
    .sort((a, b) => (a.sysid ?? 0) - (b.sysid ?? 0))
  const twinNow = Date.now()

  // ---- 城市模型列表 ----
  const [models, setModels] = useState([])
  const [modelsError, setModelsError] = useState(null)

  // ---- 实时态势 ----
  const [situation, setSituation] = useState(null)


  // ---- 灾害模拟 ----
  const [selectedSimId, setSelectedSimId] = useState(null)
  const [simDetail, setSimDetail] = useState(null)
  const [simLoading, setSimLoading] = useState(false)
  const [simError, setSimError] = useState(null)

  // ---- 创建模拟表单 ----
  const [simForm, setSimForm] = useState({
    type: 'FLOOD',
    centerLat: '',
    centerLon: '',
    radiusKm: '',
    durationMin: '',
    depthM: '',
    windSpeed: '',
    magnitude: '',
  })
  const [simFormError, setSimFormError] = useState(null)
  const [simFormSuccess, setSimFormSuccess] = useState(null)
  const [creatingSim, setCreatingSim] = useState(false)

  // ---- 态势标绘 ----
  const [markers, setMarkers] = useState([])
  const [markerForm, setMarkerForm] = useState({
    type: 'POINT',
    lat: '',
    lon: '',
    label: '',
  })
  const [markerError, setMarkerError] = useState(null)
  const [markerSuccess, setMarkerSuccess] = useState(null)
  const [creatingMarker, setCreatingMarker] = useState(false)

  // ---- 轮询城市模型 + 实时态势 + 标绘 ----
  useEffect(() => {
    const controller = new AbortController()
    let timer = null
    let stopped = false

    const load = async () => {
      try {
        const [modelsData, situationData, markersData] = await Promise.all([
          listCityModels().catch(() => []),
          getCitySituation().catch(() => null),
          listCityMarkers().catch(() => []),
        ])
        if (controller.signal.aborted || stopped) return
        const modelsList = Array.isArray(modelsData) ? modelsData : (modelsData && modelsData.models) || []
        setModels(modelsList)
        setModelsError(null)
        setSituation(situationData)

        const markersList = Array.isArray(markersData) ? markersData : (markersData && markersData.markers) || []
        setMarkers(markersList)
      } catch (e) {
        if (controller.signal.aborted || stopped) return
        setModelsError(e && e.message ? e.message : String(e))
      }
    }

    load()
    timer = setInterval(load, POLL_MS)

    return () => {
      stopped = true
      controller.abort()
      clearInterval(timer)
    }
  }, [])

  // ---- 选中模拟 → 加载详情 ----
  useEffect(() => {
    if (selectedSimId == null) {
      setSimDetail(null)
      return
    }
    let cancelled = false
    const load = async () => {
      setSimLoading(true)
      setSimError(null)
      try {
        const detail = await getCitySimulation(selectedSimId)
        if (cancelled) return
        setSimDetail(detail)
      } catch (e) {
        if (cancelled) return
        setSimError(e && e.message ? e.message : String(e))
      } finally {
        if (!cancelled) setSimLoading(false)
      }
    }
    load()
    return () => { cancelled = true }
  }, [selectedSimId])

  // ---- 创建灾害模拟 ----
  const handleCreateSim = useCallback(async () => {
    setSimFormError(null)
    const centerLat = Number(simForm.centerLat)
    const centerLon = Number(simForm.centerLon)
    const radiusKm = Number(simForm.radiusKm)
    if (!Number.isFinite(centerLat) || !Number.isFinite(centerLon)) {
      setSimFormError('中心坐标必须为有效数字')
      return
    }
    if (!Number.isFinite(radiusKm) || radiusKm <= 0) {
      setSimFormError('影响半径必须为正数')
      return
    }

    // durationMin 对 flood/fire/earthquake 必填
    const needsDuration = TYPES_REQUIRING_DURATION.includes(simForm.type)
    if (needsDuration) {
      const durationMin = Number(simForm.durationMin)
      if (!simForm.durationMin || !Number.isFinite(durationMin) || durationMin <= 0) {
        setSimFormError('时长（分钟）为必填项，必须为正数')
        return
      }
    }

    // 灾害类型特定参数验证
    const extraParams = DISASTER_EXTRA_PARAMS[simForm.type] || []
    for (const param of extraParams) {
      const val = Number(simForm[param.key])
      if (!simForm[param.key] || !Number.isFinite(val)) {
        setSimFormError(`${param.label}为必填项`)
        return
      }
      if (param.key === 'depthM' && val <= 0) {
        setSimFormError('水深必须大于0')
        return
      }
      if (param.key === 'windSpeed' && val < 0) {
        setSimFormError('风速不能为负数')
        return
      }
      if (param.key === 'magnitude' && val <= 0) {
        setSimFormError('震级必须大于0')
        return
      }
    }

    const queryParams = {
      centerLat,
      centerLon,
      radiusKm,
    }
    if (needsDuration) {
      queryParams.durationMin = Number(simForm.durationMin)
    }
    // 传递灾害类型特定参数
    for (const param of extraParams) {
      queryParams[param.key] = Number(simForm[param.key])
    }
    setCreatingSim(true)
    try {
      const data = await createCitySimulation(simForm.type.toLowerCase(), queryParams)
      const newId = pick(data, 'id', 'simulationId')
      if (newId != null) setSelectedSimId(newId)
      setSimForm((prev) => ({ ...prev, centerLat: '', centerLon: '', radiusKm: '', durationMin: '', depthM: '', windSpeed: '', magnitude: '' }))
      setSimFormSuccess('灾害模拟创建成功')
    } catch (e) {
      setSimFormError('创建模拟失败：' + (e && e.message ? e.message : String(e)))
    } finally {
      setCreatingSim(false)
    }
  }, [simForm])


  // ---- 创建态势标绘 ----
  const handleCreateMarker = useCallback(async () => {
    setMarkerError(null)
    const lat = Number(markerForm.lat)
    const lon = Number(markerForm.lon)
    if (!Number.isFinite(lat) || !Number.isFinite(lon)) {
      setMarkerError('坐标必须为有效数字')
      return
    }
    // 字段名照后端 SituationMarker：coordinates 是 [[lat, lon], ...]（旧代码发 lat/lon 被静默丢弃，
    // 标绘创建出来没有坐标；显示端同样要读 coordinates[0]）
    const payload = {
      type: markerForm.type,
      coordinates: [[lat, lon]],
      label: markerForm.label.trim() || undefined,
    }
    setCreatingMarker(true)
    try {
      await createCityMarker(payload)
      setMarkerForm((prev) => ({ ...prev, lat: '', lon: '', label: '' }))
      setMarkerSuccess('态势标绘创建成功')
    } catch (e) {
      setMarkerError('创建标绘失败：' + (e && e.message ? e.message : String(e)))
    } finally {
      setCreatingMarker(false)
    }
  }, [markerForm])

  const updateSimForm = useCallback((key, value) => {
    setSimForm((prev) => ({ ...prev, [key]: value }))
  }, [])

  const updateMarkerForm = useCallback((key, value) => {
    setMarkerForm((prev) => ({ ...prev, [key]: value }))
  }, [])

  // 派生：哪些态势层是后端模拟生成的（后端 simulatedLayers 字段，缺省视为前向兼容=true）
  const simulatedLayers = Array.isArray(pick(situation, 'simulatedLayers'))
    ? pick(situation, 'simulatedLayers')
    : (situation ? ['vehicles', 'personnel', 'alerts'] : [])
  const isSimLayer = (name) => simulatedLayers.includes(name)

  // 派生：态势实体计数
  const entityCounts = situation ? {
    drones: Array.isArray(pick(situation, 'drones')) ? pick(situation, 'drones').length : 0,
    vehicles: Array.isArray(pick(situation, 'vehicles')) ? pick(situation, 'vehicles').length : 0,
    persons: Array.isArray(pick(situation, 'persons')) ? pick(situation, 'persons').length : 0,
    alerts: Array.isArray(pick(situation, 'alerts')) ? pick(situation, 'alerts').length : 0,
  } : { drones: 0, vehicles: 0, persons: 0, alerts: 0 }

  return (
    <div className="page">
      <h2 className="page-title">数字孪生城市</h2>

      {modelsError && (
        <div className="notice crit" style={{ fontSize: 11 }}>
          ⚠ {modelsError}
        </div>
      )}

      <div style={{ display: 'flex', gap: 12, flexWrap: 'wrap' }}>
        {/* 左列：城市模型 + 实时态势 + 标绘 */}
        <div style={{ flex: '1 1 420px', minWidth: 360, display: 'flex', flexDirection: 'column', gap: 8 }}>
          {/* 城市模型列表 */}
          <div style={{ ...cardStyle, padding: 0, overflow: 'hidden' }}>
            <div style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)' }}>
              <span style={{ fontSize: 11, color: 'var(--text)' }}>城市模型（{models.length}）</span>
            </div>
            <div style={{ maxHeight: 200, overflowY: 'auto' }}>
              {models.length === 0 ? (
                <div className="empty-hint">暂无城市模型</div>
              ) : (
                models.map((m, i) => {
                  const mid = pick(m, 'id', 'modelId')
                  return (
                    <div key={mid != null ? mid : `model-${i}`} style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', borderLeft: '3px solid var(--cyan)' }}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                        <span style={{ fontSize: 9, color: 'var(--cyan)', fontWeight: 'bold' }}>#{mid != null ? mid : '?'}</span>
                        <span style={{ fontSize: 11, color: 'var(--text)' }}>{pick(m, 'name') || '--'}</span>
                      </div>
                      <div style={{ fontSize: 9, color: 'var(--dim-2)', marginTop: 2 }}>
                        {pick(m, 'description') || '--'} · {fmtTime(pick(m, 'createdAt', 'created'))}
                      </div>
                    </div>
                  )
                })
              )}
            </div>
          </div>

          {/* 实时态势 */}
          <div style={{ ...cardStyle, padding: 10 }}>
            <div style={{ fontSize: 11, color: 'var(--text)', marginBottom: 6 }}>实时态势</div>
            {situation ? (
              <div style={{ display: 'flex', gap: 12, flexWrap: 'wrap' }}>
                <div style={{ fontSize: 10, color: 'var(--dim-2)' }}>无人机：<b style={{ color: 'var(--cyan)' }}>{entityCounts.drones}</b>（真机）</div>
                <div style={{ fontSize: 10, color: 'var(--dim-2)' }}>车辆：<b style={{ color: 'var(--ok)' }}>{entityCounts.vehicles}</b>{isSimLayer('vehicles') && <span style={{ color: 'var(--warn)' }}>·模拟</span>}</div>
                <div style={{ fontSize: 10, color: 'var(--dim-2)' }}>人员：<b style={{ color: 'var(--text)' }}>{entityCounts.persons}</b>{isSimLayer('personnel') && <span style={{ color: 'var(--warn)' }}>·模拟</span>}</div>
                <div style={{ fontSize: 10, color: 'var(--dim-2)' }}>告警：<b style={{ color: 'var(--crit)' }}>{entityCounts.alerts}</b>{isSimLayer('alerts') && <span style={{ color: 'var(--warn)' }}>·模拟</span>}</div>
              </div>
            ) : (
              <div className="empty-hint">暂无态势数据</div>
            )}
          </div>

          {/* M13 每机实时孪生同步（WS 帧，非 REST 轮询） */}
          <div style={{ ...cardStyle, padding: 0, overflow: 'hidden' }}>
            <div style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)', display: 'flex', justifyContent: 'space-between' }}>
              <span style={{ fontSize: 11, color: 'var(--text)' }}>实时孪生同步（{twinRows.length}）</span>
              <span style={{ fontSize: 9, color: 'var(--dim-2)' }}>TWIN_STATE_SYNC · 1Hz</span>
            </div>
            <div style={{ maxHeight: 220, overflowY: 'auto' }}>
              {twinRows.length === 0 ? (
                <div style={{ fontSize: 10, color: 'var(--dim-2)', padding: 12, textAlign: 'center', lineHeight: 1.6 }}>
                  暂无孪生同步帧<br />
                  <span style={{ fontSize: 9 }}>仅带机载边缘栈（传感器融合上报）的无人机进孪生；其余设备不在此列，属已知边界</span>
                </div>
              ) : (
                twinRows.map((t, i) => {
                  const freshness = twinSyncFreshness(t, twinNow)
                  return (
                    <div key={t.sysid != null ? t.sysid : `twin-${i}`} style={{ padding: '5px 10px', borderBottom: '1px solid var(--line-2)', borderLeft: `3px solid ${freshness === 'fresh' ? 'var(--ok)' : 'var(--dim)'}` }}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                        <span style={{ fontSize: 10, color: 'var(--cyan)', fontWeight: 'bold' }}>
                          #{t.sysid != null ? t.sysid : '?'}
                          <span style={{ color: freshness === 'fresh' ? 'var(--ok)' : 'var(--warn)', fontWeight: 'normal', marginLeft: 6 }}>
                            {freshness === 'fresh' ? '在线' : '失联'}
                          </span>
                        </span>
                        <span style={{ fontSize: 9, color: 'var(--dim-2)', fontFamily: 'var(--mono)' }}>
                          {t.lat != null && t.lon != null ? `${t.lat.toFixed(5)}, ${t.lon.toFixed(5)}` : '--'}
                        </span>
                      </div>
                      <div style={{ fontSize: 9, color: 'var(--dim-2)', marginTop: 2, display: 'flex', gap: 10, flexWrap: 'wrap' }}>
                        <span>高度 <b style={{ color: 'var(--text)' }}>{t.altM != null ? `${t.altM.toFixed(1)} m` : '--'}</b></span>
                        <span>航向 <b style={{ color: 'var(--text)' }}>{t.headingDeg != null ? `${t.headingDeg.toFixed(0)}°` : '--'}</b></span>
                        <span>速度 <b style={{ color: 'var(--text)' }}>{t.velocity != null ? `${t.velocity.toFixed(1)} m/s` : '--'}</b></span>
                        <span>电量 <b style={{ color: 'var(--text)' }}>{fmtBattery(t.battery)}</b></span>
                        <span title="相邻两次同步的位置位移（云端同源估计，非独立实测偏差）">
                          漂移 <b style={{ color: 'var(--text)' }}>{t.driftM != null ? `${t.driftM.toFixed(1)} m` : '--'}</b>
                        </span>
                        <span>同步 <b style={{ color: 'var(--text)' }}>{((twinNow - t.receivedAt) / 1000).toFixed(0)}s 前</b></span>
                      </div>
                    </div>
                  )
                })
              )}
            </div>
          </div>

          {/* 态势标绘 */}
          <div style={{ ...cardStyle, padding: 0, overflow: 'hidden' }}>
            <div style={{ padding: '6px 10px', borderBottom: '1px solid var(--line-2)' }}>
              <span style={{ fontSize: 11, color: 'var(--text)' }}>态势标绘（{markers.length}）</span>
            </div>
            <div style={{ maxHeight: 160, overflowY: 'auto' }}>
              {markers.length === 0 ? (
                <div className="empty-hint">暂无标绘</div>
              ) : (
                markers.map((m, i) => {
                  const markerType = pick(m, 'type')
                  const meta = MARKER_TYPE_META[markerType] || { color: 'var(--dim)', label: markerType || '--' }
                  // 坐标读后端真实字段 coordinates：[[lat, lon], ...]（兼容单点 [lat, lon] 形状）
                  const coords = pick(m, 'coordinates')
                  let lat = null
                  let lon = null
                  if (Array.isArray(coords) && coords.length > 0) {
                    if (Array.isArray(coords[0])) { [lat, lon] = coords[0] } else { [lat, lon] = coords }
                  }
                  return (
                    <div key={pick(m, 'id', 'markerId') ?? `marker-${i}`} style={{ padding: '4px 10px', borderBottom: '1px solid var(--line-2)', borderLeft: `3px solid ${meta.color}` }}>
                      <div style={{ fontSize: 9, display: 'flex', gap: 6, alignItems: 'center' }}>
                        <span style={{ color: meta.color, fontWeight: 'bold' }}>[{meta.label}]</span>
                        <span style={{ color: 'var(--text)' }}>{pick(m, 'label') || '--'}</span>
                        <span style={{ color: 'var(--dim-2)', fontFamily: 'var(--mono)' }}>
                          {lat != null ? Number(lat).toFixed(4) : '--'}, {lon != null ? Number(lon).toFixed(4) : '--'}
                        </span>
                      </div>
                    </div>
                  )
                })
              )}
            </div>
          </div>

          {/* 创建标绘 */}
          <div style={{ ...cardStyle, padding: 10 }}>
            <div style={{ fontSize: 11, color: 'var(--text)', marginBottom: 6 }}>创建标绘</div>
            {markerError && <div style={{ color: 'var(--crit)', fontSize: 10, marginBottom: 4 }}>⚠ {markerError}</div>}
            {markerSuccess && <div style={{ color: 'var(--ok)', fontSize: 10, marginBottom: 4 }}>✓ {markerSuccess}</div>}
            <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
              <div style={{ flex: '1 1 100px' }}>
                <select aria-label="标绘类型" value={markerForm.type} onChange={(e) => updateMarkerForm('type', e.target.value)} style={modalInputStyle}>
                  {Object.entries(MARKER_TYPE_META).map(([k, v]) => <option key={k} value={k}>{v.label}</option>)}
                </select>
              </div>
              <div style={{ flex: '1 1 100px' }}>
                <input type="number" step="any" aria-label="标绘纬度" placeholder="纬度" value={markerForm.lat} onChange={(e) => updateMarkerForm('lat', e.target.value)} style={modalInputStyle} />
              </div>
              <div style={{ flex: '1 1 100px' }}>
                <input type="number" step="any" aria-label="标绘经度" placeholder="经度" value={markerForm.lon} onChange={(e) => updateMarkerForm('lon', e.target.value)} style={modalInputStyle} />
              </div>
              <div style={{ flex: '1 1 120px' }}>
                <input type="text" aria-label="标绘标签" placeholder="标签" value={markerForm.label} onChange={(e) => updateMarkerForm('label', e.target.value)} style={modalInputStyle} />
              </div>
              <button onClick={handleCreateMarker} disabled={creatingMarker} style={{ ...miniBtnStyle, color: 'var(--cyan)', borderColor: 'var(--cyan)', opacity: creatingMarker ? 0.5 : 1, cursor: creatingMarker ? 'not-allowed' : 'pointer' }}>{creatingMarker ? '创建中…' : '创建'}</button>
            </div>
          </div>
        </div>

        {/* 右列：灾害模拟 */}
        <div style={{ flex: '1 1 420px', minWidth: 360, display: 'flex', flexDirection: 'column', gap: 8 }}>
          {/* 创建灾害模拟 */}
          <div style={{ ...cardStyle, padding: 10 }}>
            <div style={{ fontSize: 11, color: 'var(--text)', marginBottom: 6 }}>创建灾害模拟</div>
            {simFormError && <div style={{ color: 'var(--crit)', fontSize: 10, marginBottom: 4 }}>⚠ {simFormError}</div>}
            {simFormSuccess && <div style={{ color: 'var(--ok)', fontSize: 10, marginBottom: 4 }}>✓ {simFormSuccess}</div>}
            <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
              <div style={{ flex: '1 1 120px' }}>
                <div style={labelStyle}>灾害类型</div>
                <select aria-label="灾害类型" value={simForm.type} onChange={(e) => updateSimForm('type', e.target.value)} style={modalInputStyle}>
                  {DISASTER_TYPES.map((t) => <option key={t.key} value={t.key}>{t.label}</option>)}
                </select>
              </div>
              <div style={{ flex: '1 1 100px' }}>
                <div style={labelStyle}>中心纬度</div>
                <input type="number" step="any" aria-label="中心纬度" value={simForm.centerLat} onChange={(e) => updateSimForm('centerLat', e.target.value)} style={modalInputStyle} placeholder="纬度" />
              </div>
              <div style={{ flex: '1 1 100px' }}>
                <div style={labelStyle}>中心经度</div>
                <input type="number" step="any" aria-label="中心经度" value={simForm.centerLon} onChange={(e) => updateSimForm('centerLon', e.target.value)} style={modalInputStyle} placeholder="经度" />
              </div>
              <div style={{ flex: '1 1 80px' }}>
                <div style={labelStyle}>半径 (km)</div>
                <input type="number" step="any" aria-label="影响半径（公里）" value={simForm.radiusKm} onChange={(e) => updateSimForm('radiusKm', e.target.value)} style={modalInputStyle} placeholder="km" />
              </div>
              <div style={{ flex: '1 1 80px' }}>
                <div style={labelStyle}>{TYPES_REQUIRING_DURATION.includes(simForm.type) ? '时长 (min) *' : '时长 (min)'}</div>
                <input type="number" aria-label="模拟时长（分钟）" value={simForm.durationMin} onChange={(e) => updateSimForm('durationMin', e.target.value)} style={modalInputStyle} placeholder={TYPES_REQUIRING_DURATION.includes(simForm.type) ? '必填' : '可选'} />
              </div>
              {/* 灾害类型特定额外参数 */}
              {(DISASTER_EXTRA_PARAMS[simForm.type] || []).map((param) => (
                <div key={param.key} style={{ flex: '1 1 100px' }}>
                  <div style={labelStyle}>{param.label} *</div>
                  <input type="number" step="any" aria-label={param.label} value={simForm[param.key]} onChange={(e) => updateSimForm(param.key, e.target.value)} style={modalInputStyle} placeholder={param.placeholder} />
                </div>
              ))}
            </div>
            <button onClick={handleCreateSim} disabled={creatingSim} style={{ ...miniBtnStyle, marginTop: 6, padding: '4px 12px', border: '1px solid var(--warn)', color: 'var(--warn)', cursor: creatingSim ? 'not-allowed' : 'pointer', opacity: creatingSim ? 0.5 : 1 }}>{creatingSim ? '创建中…' : '创建模拟'}</button>
          </div>

          {/* 模拟详情 */}
          {selectedSimId != null && (
            <div style={{ ...cardStyle, padding: 10 }}>
              <div style={{ fontSize: 11, color: 'var(--text)', marginBottom: 6, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                <span>模拟详情 #{selectedSimId}</span>
              </div>
              {simError && <div style={{ fontSize: 10, color: 'var(--crit)', marginBottom: 4 }}>⚠ {simError}</div>}
              {simLoading ? (
                <div style={{ fontSize: 10, color: 'var(--cyan)' }}>加载中…</div>
              ) : simDetail ? (
                <div style={{ fontSize: 10, color: 'var(--dim-2)', display: 'flex', flexDirection: 'column', gap: 3 }}>
                  <div>类型：<span style={{ color: 'var(--text)' }}>{DISASTER_TYPES.find((t) => t.key === pick(simDetail, 'type'))?.label || pick(simDetail, 'type') || '--'}</span></div>
                  <div>状态：<span style={{ color: SIM_STATUS_META[pick(simDetail, 'status')]?.color || 'var(--text)' }}>{SIM_STATUS_META[pick(simDetail, 'status')]?.label || pick(simDetail, 'status') || '--'}</span></div>
                  <div>影响半径：{pick(simDetail, 'radiusKm') != null ? `${Number(pick(simDetail, 'radiusKm')).toFixed(1)} km` : '--'}</div>
                  <div>当前帧：{pick(simDetail, 'currentFrame', 'frame') != null ? pick(simDetail, 'currentFrame', 'frame') : '--'}</div>
                </div>
              ) : (
                <div className="empty-hint">暂无模拟详情</div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  )
}

