import { beforeEach, describe, expect, it, vi } from 'vitest'

describe('mock api', () => {
  beforeEach(() => {
    vi.resetModules()
  })

  it('caps frequency after three bids for the same user', async () => {
    const { mockRunBid, mockBidTrace, mockUpdateExperiments } = await import('./mocks')
    const payload = { slotCode: 'slot-01', region: '110000', age: 28, gender: 1, userId: 'u-1' }

    const first = await mockRunBid(payload)
    const second = await mockRunBid(payload)
    const third = await mockRunBid(payload)
    const fourth = await mockRunBid(payload)

    expect(first.result.winner?.adId).toBe(110)
    expect(second.result.winner?.adId).toBe(110)
    expect(third.result.winner?.adId).toBe(110)
    expect(fourth.result.winner?.adId).toBe(106)
    expect(fourth.result.payPrice).toBe(0.81)
    expect(fourth.result.trace?.candidates[0]).toMatchObject({ adId: 110, result: 'FREQ_CAPPED' })
    expect((await mockBidTrace(fourth.result.requestId)).candidates[0].result).toBe('FREQ_CAPPED')
    const other = await mockRunBid({ ...payload, userId: 'u-2' })
    expect(other.result.trace?.candidates[0].result).toBe('SUCCESS')
    await mockUpdateExperiments({ frequencyEnabled: false })
    const uncapped = await mockRunBid(payload)
    expect(uncapped.result.trace?.candidates[0].result).toBe('SUCCESS')
  })

  it('filters and paginates ads', async () => {
    const { mockAds } = await import('./mocks')
    const page = await mockAds({ pageNum: 1, pageSize: 5, status: 1 })
    expect(page.list.length).toBeLessThanOrEqual(5)
    expect(page.list.every((ad) => ad.status === 1)).toBe(true)
    expect(page.total).toBeGreaterThan(0)
  })

  it('returns data explorer rows and CSV-friendly columns', async () => {
    const { mockData } = await import('./mocks')
    const data = await mockData('bid_log', { limit: 3 })
    expect(data.columns).toContain('request_id')
    expect(data.rows.length).toBe(3)
  })

  it('updates experiment switches', async () => {
    const { mockExperiments, mockUpdateExperiments } = await import('./mocks')
    const before = await mockExperiments()
    expect(before.frequencyEnabled).toBe(true)
    const after = await mockUpdateExperiments({ frequencyEnabled: false, frequencyMaxPerHour: 7 })
    expect(after.frequencyEnabled).toBe(false)
    expect(after.frequencyMaxPerHour).toBe(7)
  })

  it('returns a self-consistent decision trace', async () => {
    const { mockBidTrace, mockRunBid } = await import('./mocks')
    const payload = { slotCode: 'slot-01', region: '110000', age: 28, gender: 1, userId: 'u-1' }

    const { result } = await mockRunBid(payload)
    expect(result.trace?.outcome).toBe('WIN')
    expect(result.trace?.winnerAdId).toBe(result.winner?.adId)
    expect(result.trace?.candidates.some((candidate) => candidate.result === 'SUCCESS')).toBe(true)

    const trace = await mockBidTrace(result.requestId)
    expect(trace.requestId).toBe(result.requestId)
    expect(trace.timings.totalMs).toBeGreaterThan(0)
  })

  it('marks which recent bids have a trace and fallback flag', async () => {
    const { mockRecentBids } = await import('./mocks')
    const rows = await mockRecentBids(10)
    expect(rows.every((row) => typeof row.hasTrace === 'boolean')).toBe(true)
    expect(rows.some((row) => row.hasTrace)).toBe(true)
    expect(rows.every((row) => typeof row.fallback === 'boolean')).toBe(true)
    expect(rows.some((row) => row.fallback)).toBe(true)
  })
})
