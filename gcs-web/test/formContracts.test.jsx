import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import HardwarePanel from '../src/components/HardwarePanel.jsx'
import SprayPanel from '../src/components/SprayPanel.jsx'
import CityTwinPanel from '../src/components/CityTwinPanel.jsx'

/**
 * 前端写请求 ↔ 后端 DTO 的字段契约回归（2026-12-21）。
 *
 * 背景：现有门禁 check-api-field-contract.py 只管 7 个响应视图，请求体字段没有门禁。
 * 健康面板「创建维护记录」（#446 已修）是第一个被发现的坏表单；对全仓前端写调用点做
 * 一次契约扫描后又发现三处同族缺陷：
 *   · 硬件面板「雷达扫描配置」发 mode:'SECTOR'+azStart/azEnd/period，后端 RadarConfig 要
 *     SECTOR_SCAN/STARE/TRACK_WHILE_SCAN + azimCenter/azimWidth/elevCenter/beamWidth/range/
 *     scanPeriodMs —— 每次提交必 400；
 *   · 喷洒面板「创建喷洒任务」发 sysid/volume/rate/segments，后端 SprayTaskRequest 要
 *     targetSysid/waypoints/targetRate/capacityMl/sprayWidth —— 必 400；状态卡读的
 *     pumpState/totalVolume/remainingVolume 后端从未返回，恒为占位；
 *   · 城市孪生「态势标绘」发 lat/lon 且类型用 ROUTE/AREA，后端 SituationMarker 要
 *     coordinates:[[lat,lon]] 且 MarkerType 是 POINT/LINE/POLYGON/CIRCLE/TEXT —— 坐标被
 *     静默丢弃、ROUTE/AREA 直接 400，列表也读 lat/lon 恒显示 '--'。
 *
 * 夹具字段名照抄后端记录（RadarConfig / SprayTaskRequest / SituationMarker / SprayTask.State）。
 */

vi.mock('../src/api.js', () => ({
  api: {
    configureRadar: vi.fn(),
    getRadarStatus: vi.fn(),
    getRadarTargets: vi.fn(),
    getRotorTelemetry: vi.fn(),
    getLidarData: vi.fn(),
    getImuData: vi.fn(),
    createSprayTask: vi.fn(),
    getSprayStatus: vi.fn(),
    getDeliverySequence: vi.fn(),
    controlGripper: vi.fn(),
  },
  listCityModels: vi.fn(),
  getCitySituation: vi.fn(),
  createCitySimulation: vi.fn(),
  getCitySimulation: vi.fn(),
  createCityMarker: vi.fn(),
  listCityMarkers: vi.fn(),
}))

const {
  api,
  listCityModels,
  getCitySituation,
  createCityMarker,
  listCityMarkers,
} = await import('../src/api.js')

beforeEach(() => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  api.getRadarStatus.mockResolvedValue(null)
  api.getRadarTargets.mockResolvedValue(null)
  api.getRotorTelemetry.mockResolvedValue(null)
  api.getLidarData.mockResolvedValue(null)
  api.getImuData.mockResolvedValue(null)
  api.configureRadar.mockResolvedValue({})
  api.createSprayTask.mockResolvedValue({ taskId: 1 })
  api.getSprayStatus.mockResolvedValue(null)
  api.getDeliverySequence.mockResolvedValue(null)
  api.controlGripper.mockResolvedValue({})
  listCityModels.mockResolvedValue([])
  getCitySituation.mockResolvedValue(null)
  listCityMarkers.mockResolvedValue([])
  createCityMarker.mockResolvedValue({})
})
afterEach(() => {
  vi.useRealTimers()
  vi.clearAllMocks()
})

describe('HardwarePanel 雷达配置 → RadarConfig', () => {
  it('提交字段名与取值照后端契约（mode 枚举 + azimCenter/azimWidth/elevCenter/beamWidth/range/scanPeriodMs/enabled）', async () => {
    render(<HardwarePanel drones={[{ sysid: 7, online: true }]} />)
    fireEvent.click(screen.getByText('下发配置'))

    await waitFor(() => expect(api.configureRadar).toHaveBeenCalledTimes(1))
    expect(api.configureRadar).toHaveBeenCalledWith({
      sysid: 7,
      mode: 'SECTOR_SCAN',
      azimCenter: 90,
      azimWidth: 180,
      elevCenter: 0,
      beamWidth: 10,
      range: 500,
      scanPeriodMs: 2000,
      enabled: true,
    })
  })

  it('扫描模式候选项就是后端 ScanMode 枚举的三个值（不再有 SECTOR/FULL）', () => {
    render(<HardwarePanel drones={[{ sysid: 7 }]} />)
    const options = Array.from(screen.getByLabelText('扫描模式').options).map((o) => o.value)
    expect(options).toEqual(['SECTOR_SCAN', 'STARE', 'TRACK_WHILE_SCAN'])
  })

  it('改表单后提交带走新值（含 enabled=false）', async () => {
    render(<HardwarePanel drones={[{ sysid: 7 }]} />)
    fireEvent.change(screen.getByLabelText('方位角中心 (°)'), { target: { value: '45' } })
    fireEvent.change(screen.getByLabelText('作用距离 (m)'), { target: { value: '800' } })
    fireEvent.click(screen.getByLabelText('启用雷达扫描'))
    fireEvent.click(screen.getByText('下发配置'))

    await waitFor(() => expect(api.configureRadar).toHaveBeenCalledTimes(1))
    const payload = api.configureRadar.mock.calls[0][0]
    expect(payload.azimCenter).toBe(45)
    expect(payload.range).toBe(800)
    expect(payload.enabled).toBe(false)
  })
})

describe('SprayPanel 创建喷洒任务 → SprayTaskRequest', () => {
  it('提交 targetSysid/waypoints/targetRate/capacityMl/sprayWidth，L 换算为 mL', async () => {
    render(<SprayPanel drones={[{ sysid: 7 }]} />)
    fireEvent.click(screen.getByText('创建喷洒任务'))

    await waitFor(() => expect(api.createSprayTask).toHaveBeenCalledTimes(1))
    expect(api.createSprayTask).toHaveBeenCalledWith({
      targetSysid: 7,
      waypoints: [
        [22.5916, 113.9345],
        [22.592, 113.935],
        [22.5924, 113.9345],
      ],
      targetRate: 1500, // 1.5 L/s → mL/s
      capacityMl: 10000, // 10 L → mL
      sprayWidth: 3,
    })
  })

  it('航点少于 2 个不发请求（后端要求起点 + 终点）', async () => {
    render(<SprayPanel drones={[{ sysid: 7 }]} />)
    fireEvent.change(screen.getByLabelText(/航点列表/), { target: { value: '22.5916,113.9345' } })
    fireEvent.click(screen.getByText('创建喷洒任务'))

    await waitFor(() => expect(screen.getByText(/至少需要 2 个航点/)).toBeTruthy())
    expect(api.createSprayTask).not.toHaveBeenCalled()
  })

  it('喷幅必须为正数', async () => {
    render(<SprayPanel drones={[{ sysid: 7 }]} />)
    fireEvent.change(screen.getByLabelText('喷幅 (m)'), { target: { value: '0' } })
    fireEvent.click(screen.getByText('创建喷洒任务'))

    await waitFor(() => expect(screen.getByText(/喷幅必须大于 0/)).toBeTruthy())
    expect(api.createSprayTask).not.toHaveBeenCalled()
  })

  it('状态卡读后端真实字段（state / remainingChemical / coverageRate / 航段）', async () => {
    api.getSprayStatus.mockResolvedValue({
      taskId: 3,
      state: 'RUNNING',
      coveredArea: 50,
      coverageRate: 62.5,
      remainingChemical: 4200,
      currentSegment: 1,
      segmentCount: 4,
    })
    render(<SprayPanel drones={[{ sysid: 7 }]} />)

    expect(await screen.findByText('喷洒中')).toBeTruthy()
    expect(screen.getByText('4.20 L')).toBeTruthy()
    // 摘要格与进度条各显示一次覆盖率（62.5 → 63%）
    expect(screen.getAllByText('63%').length).toBeGreaterThan(0)
    expect(screen.getByText('1/4')).toBeTruthy()
  })
})

describe('CityTwinPanel 态势标绘 → SituationMarker', () => {
  it('创建提交 coordinates:[[lat,lon]] 与 MarkerType 枚举值', async () => {
    render(<CityTwinPanel twinStates={{}} />)
    await waitFor(() => expect(listCityModels).toHaveBeenCalled())

    fireEvent.change(screen.getByLabelText('标绘类型'), { target: { value: 'CIRCLE' } })
    fireEvent.change(screen.getByLabelText('标绘纬度'), { target: { value: '22.6' } })
    fireEvent.change(screen.getByLabelText('标绘经度'), { target: { value: '113.9' } })
    fireEvent.change(screen.getByLabelText('标绘标签'), { target: { value: '新点' } })
    fireEvent.click(screen.getByText('创建'))

    await waitFor(() => expect(createCityMarker).toHaveBeenCalledTimes(1))
    expect(createCityMarker).toHaveBeenCalledWith({
      type: 'CIRCLE',
      coordinates: [[22.6, 113.9]],
      label: '新点',
    })
  })

  it('标绘类型候选项就是后端 MarkerType 的五个值（不再有 ROUTE/AREA）', async () => {
    render(<CityTwinPanel twinStates={{}} />)
    await waitFor(() => expect(listCityModels).toHaveBeenCalled())
    const options = Array.from(screen.getByLabelText('标绘类型').options).map((o) => o.value)
    expect(options).toEqual(['POINT', 'LINE', 'POLYGON', 'CIRCLE', 'TEXT'])
  })

  it('列表读 coordinates 显示坐标（旧代码读 lat/lon 恒为 --）', async () => {
    listCityMarkers.mockResolvedValue([
      { id: 'm1', type: 'POLYGON', coordinates: [[22.5916, 113.9345]], label: '禁区' },
    ])
    render(<CityTwinPanel twinStates={{}} />)

    expect(await screen.findByText('禁区')).toBeTruthy()
    expect(screen.getByText('[多边形]')).toBeTruthy()
    expect(screen.getByText('22.5916, 113.9345')).toBeTruthy()
  })
})
