import { describe, it, expect, vi } from 'vitest'
import { quoteReader, liveQuote, QUOTE_REREAD_MS } from './liveQuotes'

/** 발굴 목록 카드의 지금 시세(2026-12-30) — 장중에도 어제 종가만 보여 종목을 하나씩 눌러야 했다. */
const answer = (price, over = {}) => ({ data: { data: { currentPrice: price, changeRate: 1.94, volume: 1200, fetchedAt: '2026-12-30T13:42:10.123', ...over } } })
const NOW = new Date('2026-12-30T04:45:00Z')   // KST 13:45

describe('목록의 지금 시세', () => {
  it('한 번에 네 종목까지만 부르고 받는 대로 넘긴다 — 못 받은 종목은 넘기지 않는다', async () => {
    let running = 0, most = 0
    const get = vi.fn(async (code) => {
      most = Math.max(most, ++running)
      await new Promise((r) => setTimeout(r, 1))
      running--
      if (code === 'C3') throw new Error('timeout')
      return code === 'C5' ? { data: { data: null } } : answer(1000)
    })
    const got = []
    await quoteReader((code, q) => got.push([code, q.price]), { get }).read(Array.from({ length: 9 }, (_, i) => 'C' + i))
    expect(most).toBe(4)
    expect(get).toHaveBeenCalledTimes(9)
    expect(got.map(([c]) => c).sort()).toEqual(['C0', 'C1', 'C2', 'C4', 'C6', 'C7', 'C8'])
  })

  it('같은 목록은 5분 안에 다시 부르지 않고, 목록이 바뀌면 바로 부른다', async () => {
    let t = 0
    const get = vi.fn(async () => answer(1000))
    const reader = quoteReader(() => {}, { get, now: () => t })
    await reader.read(['A', 'B'])
    t = QUOTE_REREAD_MS - 1
    await reader.read(['A', 'B'])
    expect(get).toHaveBeenCalledTimes(2)
    await reader.read(['A', 'C'])
    expect(get).toHaveBeenCalledTimes(4)
    t += QUOTE_REREAD_MS
    await reader.read(['A', 'C'])
    expect(get).toHaveBeenCalledTimes(6)
    await reader.read([])
    expect(get).toHaveBeenCalledTimes(6)
  })

  it('화면을 떠나면 남은 종목은 부르지 않고 늦게 온 답은 버린다', async () => {
    const waiting = []
    const get = vi.fn(() => new Promise((r) => waiting.push(r)))
    const got = []
    const reader = quoteReader((code) => got.push(code), { get })
    const done = reader.read(['A', 'B', 'C', 'D', 'E', 'F'])
    reader.stop()
    waiting.forEach((r) => r(answer(1000)))
    await done
    expect(get).toHaveBeenCalledTimes(4)
    expect(got).toEqual([])
  })

  it('오늘 거래가 없는 종목은 값을 만들지 않는다 — 장전 자리값·거래정지를 지금 시세라 하지 않는다', async () => {
    const got = []
    const get = async (code) => answer(1000, code === 'A' ? { volume: 0 } : code === 'B' ? { volume: null } : code === 'D' ? { currentPrice: 0 } : {})
    await quoteReader((code) => got.push(code), { get }).read(['A', 'B', 'C', 'D'])
    expect(got).toEqual(['C'])
  })

  it('시각을 같이 보이고, 어제 받은 값은 쓰지 않는다', () => {
    const q = { price: 1000, change: 1.94, at: '2026-12-30T13:42:10.123' }
    expect(liveQuote(q, NOW)).toEqual({ ...q, basis: '13:42' })
    expect(liveQuote({ ...q, at: '2026-12-29T19:58:00' }, NOW)).toBe(null)
    expect(liveQuote(undefined, NOW)).toBe(null)
  })
})
