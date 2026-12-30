import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'

vi.mock('@/utils/api', () => ({
  marketAPI: { getSimpleStatus: vi.fn() },
  globalFuturesAPI: { getQuote: vi.fn() }
}))

import MarketInfoWidget from './MarketInfoWidget.vue'
import { marketAPI, globalFuturesAPI } from '@/utils/api'

const mountWith = async (indexAsOf) => {
  marketAPI.getSimpleStatus.mockResolvedValue({ data: { success: true, data: { kospiIndex: 5238.44, kospiChange: 1.93, combinedAdr: 109.4, indexAsOf } } })
  globalFuturesAPI.getQuote.mockResolvedValue({ data: null })
  const w = mount(MarketInfoWidget)
  await flushPromises()
  const label = w.find('.update-time').text()
  w.unmount()
  return label
}

/** 시장 HUD 의 기준 시점(2026-12-30). 재현: 장 전·휴장일에 직전 거래일 지수를 '오전 11:57 기준'이라 했다 — 받은 시각이지 지수의 시각이 아니다. */
describe('MarketInfoWidget — 지수가 언제 것인지', () => {
  beforeEach(() => { vi.useFakeTimers({ now: new Date('2026-12-30T02:57:00Z'), toFake: ['Date'] }) })
  afterEach(() => { vi.useRealTimers() })

  it('지수가 오늘 것이 아니면 그 거래일 종가라고 말한다', async () => {
    expect(await mountWith('2026-12-29')).toBe('지수 12/29 종가')
  })

  it('오늘 지수면 받은 시각', async () => {
    expect(await mountWith('2026-12-30')).toMatch(/기준$/)
  })

  it('거래일을 모르면(옛 응답) 받은 시각', async () => {
    expect(await mountWith(undefined)).toMatch(/기준$/)
  })
})
