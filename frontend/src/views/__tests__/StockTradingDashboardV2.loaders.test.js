import { describe, it, expect, vi } from 'vitest'

// 허브 로더가 쓰는 API 만 바꿔 끼운다 — 나머지는 그대로(호출하지 않는다)
vi.mock('../../utils/api', async (importOriginal) => ({
  ...(await importOriginal()),
  marketAPI: { getStatus: vi.fn() },
  sectorAPI: { getSectorTrading: vi.fn() },
  tradingIndicatorAPI: { getNasdaqFutures: vi.fn() },
  investorAPI: { getAllConsecutiveBuy: vi.fn(), getTopTradesRealtime: vi.fn(), getTopTrades: vi.fn() }
}))

import Comp from '../StockTradingDashboardV2.vue'
import { marketAPI, sectorAPI, tradingIndicatorAPI, investorAPI } from '../../utils/api'

const M = Comp.methods
const ok = (data) => ({ data: { success: true, data } })
const STATUS = {
  kospi: { indexClose: 2900, indexChangeRate: 0.5 },
  kosdaq: { indexClose: 850, indexChangeRate: -0.2 },
  combinedAdr: null, diagnosis: '진단'
}
const hub = () => ({
  marketData: {}, sectorData: [], globalData: {}, supplyPanelData: null,
  sections: { marketMap: { loading: false, error: false } },
  extractData: M.extractData, hasSectorData: M.hasSectorData, flattenInvestorMap: M.flattenInvestorMap,
  closedTodayInfo: null, noteClosedToday: M.noteClosedToday
})

/**
 * 허브 로더는 받았는지(true/false)를 돌려준다(2026-10-07).
 *
 * 재현: 60초 갱신이 전부 실패해도 갱신 시각이 '방금'으로 바뀌었다(2026-10-04 점검의 남은 LOW) — 로더가 실패를 삼키고 아무것도
 * 돌려주지 않아 허브가 받았는지 알 수 없었다. 응답 모양은 설정(restoreMocks)이 테스트마다 되돌리므로 각 테스트에서 정한다.
 */
describe('시장 한 줄 — 받았는지', () => {
  it('응답을 받으면 true', async () => {
    marketAPI.getStatus.mockResolvedValue(ok(STATUS))
    expect(await M.loadMarketLine.call(hub())).toBe(true)
  })

  it('재현: 실패·빈 응답이면 false', async () => {
    marketAPI.getStatus.mockRejectedValue(new Error('network'))
    expect(await M.loadMarketLine.call(hub())).toBe(false)
    marketAPI.getStatus.mockResolvedValue(ok(null))
    expect(await M.loadMarketLine.call(hub())).toBe(false)
  })
})

describe('시장 지도 — 받았는지', () => {
  it('재현: 세 호출이 다 실패하면 false', async () => {
    sectorAPI.getSectorTrading.mockRejectedValue(new Error('x'))
    marketAPI.getStatus.mockRejectedValue(new Error('x'))
    tradingIndicatorAPI.getNasdaqFutures.mockRejectedValue(new Error('x'))
    const ctx = hub()
    expect(await M.loadMarketMap.call(ctx)).toBe(false)
    expect(ctx.sections.marketMap.loading).toBe(false)
  })

  it('하나라도 화면에 쓸 값이 오면 true', async () => {
    sectorAPI.getSectorTrading.mockRejectedValue(new Error('x'))
    marketAPI.getStatus.mockResolvedValue(ok(STATUS))
    tradingIndicatorAPI.getNasdaqFutures.mockRejectedValue(new Error('x'))
    expect(await M.loadMarketMap.call(hub())).toBe(true)
  })
})

describe('수급 패널 — 받았는지', () => {
  it('재현: 세 호출이 다 실패하면 false', async () => {
    investorAPI.getAllConsecutiveBuy.mockRejectedValue(new Error('x'))
    investorAPI.getTopTradesRealtime.mockRejectedValue(new Error('x'))
    investorAPI.getTopTrades.mockRejectedValue(new Error('x'))
    const ctx = hub()
    expect(await M.loadSupplyPanel.call(ctx)).toBe(false)
    expect(ctx.supplyPanelData.state).toBe('ready')   // 화면은 종전대로 실패를 보인다
  })

  it('빈 순위도 응답이다 — 10시 전 기관 순위는 비는 게 정상', async () => {
    investorAPI.getAllConsecutiveBuy.mockRejectedValue(new Error('x'))
    investorAPI.getTopTradesRealtime.mockResolvedValue(ok([]))
    expect(await M.loadSupplyPanel.call(hub())).toBe(true)
  })
})

describe('수급 패널 — 줄마다 시점(2026-10-07)', () => {
  it('재현: 10시 전 외국인은 장중 순위·기관은 DB 전일 확정 — 한 이름표로 묶지 않고 줄마다 적는다', async () => {
    investorAPI.getAllConsecutiveBuy.mockResolvedValue(ok({ FOREIGN: [{ stockCode: '086520', investorType: 'FOREIGN', consecutiveDays: 4, endDate: '2026-10-06' }] }))
    investorAPI.getTopTradesRealtime.mockImplementation((type) => type === 'FOREIGN'
      ? Promise.resolve(ok([{ tradeDate: '2026-10-07', asOf: '2026-10-07T09:40:12', netBuyAmount: 120 }]))
      : Promise.resolve(ok([{ tradeDate: '2026-10-06', netBuyAmount: 80 }])))
    const ctx = hub()
    await M.loadSupplyPanel.call(ctx)
    expect(ctx.supplyPanelData.daily.map(d => d.basis)).toEqual(['10.07 09:40 장중 가집계', '10.06 가집계(14:30 기준)'])
    expect(ctx.supplyPanelData.consecutiveThrough).toBe('10.06까지 가집계')
    expect(ctx.supplyPanelData.totalNote).toContain('가집계')
  })
})

// 2026-10-19: 시장 한 줄은 지수 값의 세션 날짜(indexAsOf)를 넘기고, 등락률을 모르면 0 으로 만들지 않는다('+0.00%' 위장, §4c)
describe('시장 한 줄 — 지수 기준일·모르는 등락률', () => {
  it('재현: 세션 날짜를 넘기고 등락률 null 은 null 그대로', async () => {
    marketAPI.getStatus.mockResolvedValue(ok({
      kospi: { indexClose: 2500, indexChangeRate: null, indexAsOf: '2026-10-30' },
      kosdaq: { indexClose: 850, indexChangeRate: -1.1, indexAsOf: '2026-10-30' },
      combinedAdr: null, diagnosis: '진단'
    }))
    const h = hub()
    await M.loadMarketLine.call(h)
    expect(h.marketData.indexAsOf).toBe('2026-10-30')
    expect(h.marketData.kospiChangeRate).toBeNull()
    expect(h.marketData.kosdaqChangeRate).toBe(-1.1)
  })

  // 2026-12-10: 코스닥 행이 없거나 지수를 못 받은 날 서버는 빈 kosdaq 객체를 준다(indexClose=null).
  // 객체가 있는지만 보고 Number(null) 을 찍어 'KOSDAQ 0.00' 으로 보였다 — 코스피 쪽은 이미 null 을 가렸다.
  it('재현: 코스닥 지수를 모르면 0.00 이 아니라 \'-\'', async () => {
    marketAPI.getStatus.mockResolvedValue(ok({
      kospi: { indexClose: 2500, indexChangeRate: 0.5, indexAsOf: '2026-12-09' },
      kosdaq: { indexClose: null, indexChangeRate: null },
      combinedAdr: null, diagnosis: '진단'
    }))
    const h = hub()
    await M.loadMarketLine.call(h)
    expect(h.marketData.kosdaqIndex).toBe('-')
    expect(h.marketData.kosdaqChangeRate).toBeNull()
    expect(h.marketData.kospiIndex).toBe('2,500.00')
  })
})

// 2026-12-10: 장 전·장 후 신호 카드는 다 읽고도 보여 줄 것이 없으면 '로딩 중입니다'라고 적었다 — 조회가 실패했거나(배포 중 등)
// 정말 신호가 없는 것인데 화면은 다음 국면(08:00·20:00)까지 계속 불러오는 중이라고 말했다.
describe('장 전·장 후 신호 카드 — 다 읽은 뒤의 문구', () => {
  const phaseHub = (phase) => ({
    ...hub(), currentPhaseKey: phase, phaseQuotes: {}, investorTop5: [], postMarketData: [], phaseFailed: false,
    phaseSignalCodes: [], loadPhaseQuotes: () => {}
  })
  it('재현: 수급 조회가 실패하면 실패했다고 기억한다', async () => {
    investorAPI.getTopTrades.mockRejectedValue(new Error('502'))
    const ctx = phaseHub('pre')
    await M.loadPhaseData.call(ctx)
    expect(ctx.phaseFailed).toBe(true)
    expect(ctx.investorTop5).toEqual([])
  })
  it('받았으면(빈 목록이어도) 실패가 아니다 — 다시 읽어 성공하면 실패 표시를 지운다', async () => {
    const ctx = phaseHub('pre')
    investorAPI.getTopTrades.mockRejectedValue(new Error('502'))
    await M.loadPhaseData.call(ctx)
    investorAPI.getTopTrades.mockResolvedValue(ok([]))
    await M.loadPhaseData.call(ctx)
    expect(ctx.phaseFailed).toBe(false)
  })
  it('재현: 빈 카드 문구가 "로딩 중"이 아니다', () => {
    for (const phase of ['pre', 'post']) {
      const text = Comp.computed.marketPhase.call({ currentPhaseKey: phase }).empty
      expect(text).not.toContain('로딩')
      expect(text).toContain('없습니다')
    }
    expect(Comp.computed.phaseEmptyText.call({ phaseFailed: true, marketPhase: { empty: 'x' } }))
      .toContain('불러오지 못했습니다')
    expect(Comp.computed.phaseEmptyText.call({ phaseFailed: false, marketPhase: { empty: '장 전 신호가 아직 없습니다' } }))
      .toBe('장 전 신호가 아직 없습니다')
  })
})
