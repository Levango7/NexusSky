import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { renderHook, act } from '@testing-library/react'

/**
 * useDrones 的两处竞态（2026-12-21）。
 *
 * ① 先发后至：快速连点两台机，先发出的那台请求若晚到，会把地图与遥测面板切成它的数据
 *    （telemetry 是「选中机」的快照，却被旧机的响应覆盖）。
 * ② 僵尸轮询：卸载（登出/令牌过期）时若有一次轮询在途，cleanup 只清得掉当前定时器；
 *    请求落地后旧代码照样再排下一轮，轮询在登录页后面继续跑。
 */

vi.mock('../src/api.js', () => ({
  api: {
    listDrones: vi.fn(),
    getTelemetry: vi.fn(),
    getTrack: vi.fn(),
    getDayTrack: vi.fn(),
  },
}))

const { api } = await import('../src/api.js')
const useDrones = (await import('../src/hooks/useDrones.js')).default

/** 每台机的遥测/轨迹都带上自己的 sysid（alt），用来分辨「现在显示的是谁的数据」。 */
const telemetryOf = (sysid) => ({ sysid, battery: 100 - sysid })
const trackOf = (sysid) => [{ lat: 30, lon: 120, alt: sysid, ts: 1 }]

beforeEach(() => {
  api.listDrones.mockResolvedValue([{ sysid: 7 }, { sysid: 8 }])
  api.getDayTrack.mockResolvedValue([])
})
afterEach(() => {
  vi.useRealTimers()
  vi.clearAllMocks()
})

describe('loadTelemetry：晚到的旧机响应不得盖到新机上', () => {
  it('先点 #7 再点 #8，#7 的响应最后才到 ⇒ telemetry 与 track 仍是 #8 的', async () => {
    let releaseSlow
    api.getTelemetry.mockImplementation((sysid) => (
      sysid === 7 ? new Promise((resolve) => { releaseSlow = resolve }) : Promise.resolve(telemetryOf(sysid))
    ))
    api.getTrack.mockImplementation((sysid) => Promise.resolve(trackOf(sysid)))

    const { result } = renderHook(() => useDrones())
    act(() => { result.current.setSelectedSysid(7) })
    act(() => { result.current.setSelectedSysid(8) })
    await act(async () => { await Promise.resolve() })
    expect(result.current.telemetry).toEqual(telemetryOf(8))

    await act(async () => { releaseSlow(telemetryOf(7)) })

    expect(result.current.telemetry, '旧实现：这里被晚到的 #7 覆盖').toEqual(telemetryOf(8))
    expect(result.current.track[0].alt, '轨迹同理').toBe(8)
  })

  it('晚到的旧机**失败**同样不得把新机的数据抹成空', async () => {
    let rejectSlow
    api.getTelemetry.mockImplementation((sysid) => (
      sysid === 7 ? new Promise((_, reject) => { rejectSlow = reject }) : Promise.resolve(telemetryOf(sysid))
    ))
    api.getTrack.mockImplementation((sysid) => Promise.resolve(trackOf(sysid)))

    const { result } = renderHook(() => useDrones())
    act(() => { result.current.setSelectedSysid(7) })
    act(() => { result.current.setSelectedSysid(8) })
    await act(async () => { await Promise.resolve() })

    await act(async () => { rejectSlow(new Error('boom')) })

    expect(result.current.telemetry).toEqual(telemetryOf(8))
    expect(result.current.track[0].alt).toBe(8)
  })

  it('选中机没变时照常落地（守卫不得把正常路径一起拦掉）', async () => {
    api.getTelemetry.mockResolvedValue(telemetryOf(7))
    api.getTrack.mockResolvedValue(trackOf(7))

    const { result } = renderHook(() => useDrones())
    act(() => { result.current.setSelectedSysid(7) })
    await act(async () => { await Promise.resolve() })

    expect(result.current.telemetry).toEqual(telemetryOf(7))
  })
})

describe('轮询：卸载时在途的请求不得再排下一轮', () => {
  it('卸载后放行在途的 listDrones，再走 2 分钟 ⇒ 不再有新的请求', async () => {
    vi.useFakeTimers()
    let release
    api.listDrones.mockImplementation(() => new Promise((resolve) => { release = resolve }))

    const { unmount } = renderHook(() => useDrones())
    await act(async () => { await vi.advanceTimersByTimeAsync(2000) })
    expect(api.listDrones).toHaveBeenCalledTimes(1)

    unmount()
    await act(async () => { release([]) })
    await act(async () => { await vi.advanceTimersByTimeAsync(120_000) })

    expect(api.listDrones, '旧实现：卸载后定时器继续排，轮询不停').toHaveBeenCalledTimes(1)
  })
})
