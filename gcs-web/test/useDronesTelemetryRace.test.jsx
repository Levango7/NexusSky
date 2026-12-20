import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { renderHook, act, waitFor, cleanup } from '@testing-library/react'

const mocks = vi.hoisted(() => ({
  listDrones: vi.fn(),
  getTelemetry: vi.fn(),
  getTrack: vi.fn(),
  getDayTrack: vi.fn(),
}))
vi.mock('../src/api.js', () => ({ api: mocks }))
import useDrones from '../src/hooks/useDrones.js'

function deferred() {
  let resolve
  const promise = new Promise((res) => { resolve = res })
  return { promise, resolve }
}

describe('useDrones：切换无人机时的遥测请求竞态', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.listDrones.mockResolvedValue([])
    mocks.getTrack.mockResolvedValue([])
    mocks.getDayTrack.mockResolvedValue([])
  })
  afterEach(() => cleanup())

  it('先发的 A 迟到返回不会覆盖后选的 B', async () => {
    const a = deferred()
    const b = deferred()
    mocks.getTelemetry.mockImplementation((sysid) => (sysid === 1 ? a.promise : b.promise))
    const { result, unmount } = renderHook(() => useDrones())

    act(() => result.current.setSelectedSysid(1))
    await waitFor(() => expect(mocks.getTelemetry).toHaveBeenCalledWith(1))
    act(() => result.current.setSelectedSysid(2))
    await waitFor(() => expect(mocks.getTelemetry).toHaveBeenCalledWith(2))

    await act(async () => { b.resolve({ sysid: 2 }); await b.promise })
    await waitFor(() => expect(result.current.telemetry).toEqual({ sysid: 2 }))
    await act(async () => { a.resolve({ sysid: 1 }); await a.promise })
    expect(result.current.telemetry).toEqual({ sysid: 2 })
    expect(result.current.track).toEqual([])
    unmount()
  })

  it('切到 B 时立即清空 A 的遥测与轨迹，不等 B 的网络响应', async () => {
    const b = deferred()
    mocks.getTelemetry.mockImplementation((sysid) => (
      sysid === 1 ? Promise.resolve({ sysid: 1 }) : b.promise
    ))
    mocks.getTrack.mockImplementation((sysid) => (
      sysid === 1 ? Promise.resolve([{ lat: 22.5, lon: 113.9, ts: 1 }]) : Promise.resolve([])
    ))
    const { result, unmount } = renderHook(() => useDrones())

    act(() => result.current.setSelectedSysid(1))
    await waitFor(() => expect(result.current.telemetry).toEqual({ sysid: 1 }))
    await waitFor(() => expect(result.current.track).toHaveLength(1))

    act(() => result.current.setSelectedSysid(2))
    await waitFor(() => expect(mocks.getTelemetry).toHaveBeenCalledWith(2))
    expect(result.current.telemetry).toBeNull()
    expect(result.current.track).toEqual([])
    unmount()
  })
})
