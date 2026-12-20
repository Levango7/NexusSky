import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import HealthPanel from '../src/components/HealthPanel.jsx'
import {
  getFleetHealth,
  listMaintenanceRecords,
  createMaintenanceRecord,
  getMaintenanceSchedule,
} from '../src/api.js'

/**
 * HealthPanel「创建维护记录」的前后端契约测试（2026-12-21）。
 *
 * 缺陷：表单发的是 type / description / scheduledAt（毫秒时间戳），而后端
 *       MaintenanceController.createRecord 必填的是 componentType / maintenanceType，
 *       日期字段是 LocalDate scheduledDate，备注是 notes —— 逐字段都对不上。
 * 后果：界面上每一次「创建记录」都是 400「componentType is required」，功能整个是坏的；
 *       列表同样读 type / description / createdAt，真实记录显示成「#7 · --」。
 *
 * 夹具照抄后端 MaintenanceRecord 的 JSON 形状（LocalDate → "YYYY-MM-DD"），
 * 枚举值照抄 ComponentType / MaintenanceType / Status。
 */

vi.mock('../src/api.js', () => ({
  getDroneHealth: vi.fn(),
  getFleetHealth: vi.fn(),
  getDroneHealthHistory: vi.fn().mockResolvedValue([]),
  getHealthWarnings: vi.fn().mockResolvedValue([]),
  listMaintenanceRecords: vi.fn().mockResolvedValue([]),
  createMaintenanceRecord: vi.fn().mockResolvedValue({}),
  getMaintenancePredictions: vi.fn().mockResolvedValue([]),
  getMaintenanceSchedule: vi.fn().mockResolvedValue([]),
}))

const healthScore = (sysid, overallScore, grade) => ({
  sysid,
  timestamp: 1760000000000,
  overallScore,
  grade,
  componentScores: {},
})

/** 后端 GET /api/v1/maintenance/records 的一条记录。 */
const record = (over = {}) => ({
  id: 'm-1',
  sysid: 7,
  componentType: 'BATTERY',
  maintenanceType: 'REPLACE',
  scheduledDate: '2026-12-25',
  completedDate: null,
  status: 'SCHEDULED',
  technician: null,
  notes: '电池鼓包',
  cost: 0,
  ...over,
})

beforeEach(() => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  getFleetHealth.mockResolvedValue([healthScore(7, 88, 'A')])
  listMaintenanceRecords.mockResolvedValue([])
  getMaintenanceSchedule.mockResolvedValue([])
  createMaintenanceRecord.mockResolvedValue({})
})
afterEach(() => {
  vi.useRealTimers()
  vi.clearAllMocks()
})

const openPanel = async () => {
  render(<HealthPanel />)
  await waitFor(() => expect(screen.getByText('#7')).toBeTruthy())
}

describe('创建维护记录：提交的字段名照后端 MaintenanceRecord', () => {
  it('选中一架机后表单 sysid 带入；提交的是 sysid/componentType/maintenanceType/scheduledDate/notes', async () => {
    await openPanel()
    fireEvent.click(screen.getByText('#7'))
    expect(screen.getByLabelText('sysid').value, '点机队行应把 sysid 带进表单').toBe('7')

    fireEvent.change(screen.getByLabelText('部件'), { target: { value: 'BATTERY' } })
    fireEvent.change(screen.getByLabelText('维护类型'), { target: { value: 'REPLACE' } })
    fireEvent.change(screen.getByLabelText('计划日期（可选）'), { target: { value: '2026-12-25' } })
    fireEvent.change(screen.getByLabelText('备注'), { target: { value: '电池鼓包' } })
    fireEvent.click(screen.getByText('创建记录'))

    await waitFor(() => expect(createMaintenanceRecord).toHaveBeenCalledTimes(1))
    // toEqual 而非 toMatchObject：旧字段（type/description/scheduledAt）一个都不该再出现
    expect(createMaintenanceRecord).toHaveBeenCalledWith({
      sysid: 7,
      componentType: 'BATTERY',
      maintenanceType: 'REPLACE',
      scheduledDate: '2026-12-25',
      notes: '电池鼓包',
    })
  })

  it('计划日期与备注留空时不传这两个键（后端默认排到明天）', async () => {
    await openPanel()
    fireEvent.click(screen.getByText('#7'))
    fireEvent.click(screen.getByText('创建记录'))

    await waitFor(() => expect(createMaintenanceRecord).toHaveBeenCalledTimes(1))
    expect(createMaintenanceRecord).toHaveBeenCalledWith({
      sysid: 7,
      componentType: 'BATTERY',
      maintenanceType: 'INSPECT',
    })
  })

  it('维护类型的候选项就是后端枚举的四个取值（不再有 ROUTINE/CALIBRATION 这类不存在的值）', async () => {
    await openPanel()
    const options = Array.from(screen.getByLabelText('维护类型').options).map((o) => o.value)
    expect(options).toEqual(['REPLACE', 'REPAIR', 'CALIBRATE', 'INSPECT'])
  })

  it('sysid 无效时不发请求，给出提示', async () => {
    await openPanel()
    fireEvent.click(screen.getByText('创建记录'))

    await waitFor(() => expect(screen.getByText(/请输入有效的无人机 sysid/)).toBeTruthy())
    expect(createMaintenanceRecord).not.toHaveBeenCalled()
  })
})

describe('维护记录 / 维护计划列表读的是后端字段', () => {
  it('记录行显示 部件 · 类型 · 状态 · 备注 · 计划/完成日期（旧代码读 type/description ⇒「#7 · --」）', async () => {
    listMaintenanceRecords.mockResolvedValue([
      record({ completedDate: '2026-12-26', status: 'COMPLETED' }),
    ])
    await openPanel()

    expect(await screen.findByText('#7 · 电池 · 更换')).toBeTruthy()
    expect(screen.getByText('COMPLETED')).toBeTruthy()
    expect(screen.getByText('电池鼓包')).toBeTruthy()
    expect(screen.getByText('计划 2026-12-25')).toBeTruthy()
    expect(screen.getByText('完成 2026-12-26')).toBeTruthy()
  })

  it('计划行读 scheduledDate：纯日期原样显示，不带「08:00:00」', async () => {
    getMaintenanceSchedule.mockResolvedValue([record()])
    await openPanel()

    expect(await screen.findByText('#7 · 电池 · 更换')).toBeTruthy()
    expect(screen.getByText('2026-12-25')).toBeTruthy()
    expect(screen.queryByText(/08:00:00/), 'LocalDate 不得经 Date.parse 变成带时区偏移的时间').toBeNull()
  })
})
