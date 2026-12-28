import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'

// api(default export) 모킹 — 컴포넌트가 마운트 시 api.get 3회 호출.
const mockGet = vi.fn()
vi.mock('../../utils/api', () => ({ default: { get: (...a) => mockGet(...a) } }))
// vue-chartjs Line 을 no-op 컴포넌트로 — jsdom 엔 canvas 미구현이라 실제 chart.js 회피.
vi.mock('vue-chartjs', () => ({ Line: { name: 'Line', props: ['data', 'options'], template: '<div class="line-stub" />' } }))

import InvestorTrendTab from './InvestorTrendTab.vue'

function mountTab(props = {}) {
  return mount(InvestorTrendTab, {
    props: { stockCode: '005930', ...props }
  })
}

const ok = (data) => ({ data: { success: true, data } })

describe('InvestorTrendTab (P-IA 분리)', () => {
  beforeEach(() => { mockGet.mockReset() })

  it('마운트 시 일별 + 외국인·기관 장중 집계 조회 — 연기금 장중 집계는 KIS 에 없어 부르지 않는다', async () => {
    mockGet.mockResolvedValue(ok([]))
    mountTab()
    await flushPromises()
    expect(mockGet).toHaveBeenCalledTimes(3)
    const surge = mockGet.mock.calls.filter(c => c[0] === '/investor/surge/trend/005930')
    expect(mockGet.mock.calls.map(c => c[0])).toContain('/investor/stock/005930')
    expect(surge.map(c => c[1].params.investorType)).toEqual(['FOREIGN', 'INSTITUTION'])
  })

  it('데이터 없으면 빈 상태 안내 노출', async () => {
    mockGet.mockResolvedValue(ok([]))
    const w = mountTab()
    await flushPromises()
    expect(w.find('.inv-no-data').exists()).toBe(true)
    expect(w.text()).toContain('투자자 매매 데이터가 없습니다')
  })

  // 2026-12-28: 하루 60칸(10분마다)이 카드로 쌓여 폰에서 열 화면을 넘겼는데, 집계가 바뀐 것은 네 번뿐이었다(서버가 추린다)
  it('장중 집계는 한 줄에 하나 — 시각·누적·새로 산 금액·그때 주가', async () => {
    mockGet.mockImplementation((url, opts) => {
      if (url === '/investor/stock/005930') return Promise.resolve(ok({ dailyTrades: [] }))
      if (opts?.params?.investorType === 'INSTITUTION') return Promise.resolve(ok([
        { snapshotTime: '10:00:00', currentRank: 1, netBuyAmount: 383.6, amountChange: null, currentPrice: 181800, changeRate: 0.55 },
        { snapshotTime: '11:00:00', currentRank: 1, netBuyAmount: 1056.49, amountChange: 670.15, currentPrice: 183100, changeRate: 1.27 },
        { snapshotTime: '14:20:00', currentRank: 2, netBuyAmount: 2518.01, amountChange: -12.3, currentPrice: 184200, changeRate: 0 }
      ]))
      return Promise.resolve(ok([]))
    })
    const w = mountTab()
    await flushPromises()
    const rows = w.findAll('.inv-tally-table tbody tr').map(r => r.findAll('td,th').map(c => c.text().replace(/\s+/g, ' ')))
    expect(rows).toEqual([
      ['10:00', '+384 1위', '첫 집계', '181,800 +0.55%'],
      ['11:00', '+1,056 1위', '+670', '183,100 +1.27%'],
      ['14:20', '+2,518 2위', '-12.3', '184,200 0.00%']
    ])
    expect(w.find('.inv-tally-note').text()).toContain('하루 네댓 번')
    expect(w.text()).not.toContain('현재가')   // 지난 시각의 가격은 현재가가 아니다
    expect(w.findAll('.inv-tab-btn').map(b => b.text())).toEqual(['외국인', '기관'])
  })

  const days = (n, one) => Array.from({ length: n }, (_, i) => {
    const d = new Date(Date.UTC(2026, 11, 24 - i))
    return { tradeDate: d.toISOString().slice(0, 10), closePrice: 10000 + i, ...one(i) }
  })
  const daily = (dailyTrades, extra = {}) => mockGet.mockImplementation((url) =>
    Promise.resolve(ok(url === '/investor/stock/005930' ? { dailyTrades, ...extra } : [])))

  // 2026-12-28: 하루가 카드 셋(380px)이라 30일이 폰 열다섯 화면이었다 — 숫자는 하루에 셋뿐이다
  it('재현: 일별 순매수는 하루 한 줄인 표 — 모르는 칸은 -, 처음엔 10일만', async () => {
    daily(days(30, i => i === 0
      ? { foreign: { netBuyAmount: -34.01 }, institution: { netBuyAmount: 352.71 }, pension: null }
      : { foreign: { netBuyAmount: 0 }, institution: { netBuyAmount: 0.03 }, pension: { netBuyAmount: -3.456 } }))
    const w = mountTab()
    await flushPromises()
    const cells = (r) => r.findAll('td,th').map(c => c.text())
    let rows = w.findAll('.inv-daily-table tbody tr')
    expect(rows).toHaveLength(10)
    expect(cells(rows[0])).toEqual(['12/24 목', '10,000', '-34.0', '+353', '-'])
    expect(cells(rows[1])).toEqual(['12/23 수', '10,001', '0', '+0.03', '-3.5'])
    expect(rows[0].findAll('td')[1].classes()).toContain('negative')
    expect(rows[1].findAll('td')[1].classes()).not.toContain('positive')   // 0 에는 색이 없다
    expect(w.text()).toContain('일별 순매수 (억원)')
    expect(w.text()).toContain('기관에는 연기금이 들어 있습니다')

    await w.find('.inv-more-btn').trigger('click')
    rows = w.findAll('.inv-daily-table tbody tr')
    expect(rows).toHaveLength(30)
    expect(w.find('.inv-more-btn').exists()).toBe(false)
  })

  it('재현: 1개월은 달력으로 한 달이다 — 거래일 30개(6주)가 아니다', async () => {
    // 평일만 90일
    const all = days(130, () => ({ foreign: { netBuyAmount: 1 }, institution: { netBuyAmount: -2 }, pension: null }))
      .filter(d => ![0, 6].includes(new Date(d.tradeDate).getUTCDay()))
    daily(all)
    const w = mountTab()
    await flushPromises()
    const line = () => w.findComponent({ name: 'Line' }).props('data')
    expect(line().labels[0]).toBe('11/24')
    expect(line().labels.at(-1)).toBe('12/24')
    const n = line().labels.length
    expect(n).toBeLessThan(25)
    // 끝값을 숫자로도 말한다. 값이 하나도 없는 주체(연기금)는 0 선을 긋지 않는다
    const legend = w.find('.inv-chart-legend').text().replace(/\s+/g, ' ')
    expect(legend).toContain(`외국인 +${n}.0억`)
    expect(legend).toContain(`기관 -${n * 2}.0억`)
    expect(legend).not.toContain('연기금')
    expect(line().datasets.map(d => d.label)).toEqual(['주가', '외국인', '기관'])
  })

  it('재현: 장 시작 전엔 어제 장중 기록이 온다 — \'(오늘)\'이라 하지 않는다(2026-11-06)', async () => {
    mockGet.mockImplementation((url, opts) => {
      if (url === '/investor/stock/005930') return Promise.resolve(ok({ dailyTrades: [] }))
      if (opts?.params?.investorType === 'FOREIGN') return Promise.resolve(ok([
        { snapshotTime: '09:30:00', snapshotDate: '2026-11-05', previousSession: true, currentRank: 1, netBuyAmount: 2659.56 }
      ]))
      return Promise.resolve(ok([]))
    })
    const w = mountTab()
    await flushPromises()
    expect(w.find('.inv-section-title').text()).toContain('(11/05)')
    expect(w.find('.inv-section-title').text()).not.toContain('오늘')
  })

  it('오늘 스냅샷이면 종전대로 (오늘)', async () => {
    mockGet.mockImplementation((url, opts) => {
      if (url === '/investor/stock/005930') return Promise.resolve(ok({ dailyTrades: [] }))
      if (opts?.params?.investorType === 'FOREIGN') return Promise.resolve(ok([
        { snapshotTime: '10:30:00', snapshotDate: '2026-11-06', previousSession: false, currentRank: 1, netBuyAmount: 10 }
      ]))
      return Promise.resolve(ok([]))
    })
    const w = mountTab()
    await flushPromises()
    expect(w.find('.inv-section-title').text()).toContain('(오늘)')
  })

  it('안내 문구는 확정치 구간을 말한다 — 없는 종목은 순위에 든 날만이라고', async () => {
    mockGet.mockImplementation((url) => {
      if (url === '/investor/stock/005930') return Promise.resolve(ok({ dailyTrades: [], confirmedFrom: '2026-09-21' }))
      return Promise.resolve(ok([]))
    })
    let w = mountTab()
    await flushPromises()
    expect(w.find('.inv-info-banner').text()).toContain('09/21 이후는 종목별 확정치')

    mockGet.mockImplementation((url) => {
      if (url === '/investor/stock/005930') return Promise.resolve(ok({ dailyTrades: [] }))
      return Promise.resolve(ok([]))
    })
    w = mountTab()
    await flushPromises()
    expect(w.find('.inv-info-banner').text()).toContain('순위(하루 상위 30)에 든 날의 기록만')
    expect(w.text()).not.toContain('20위')
  })

  // 조회 실패를 '데이터가 없습니다'라 하지 않는다 — 없음은 서버가 404 로 답한다
  it('재현: 조회 실패와 자료 없음은 다른 말이다', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    mockGet.mockRejectedValue({ response: { status: 404 } })
    let w = mountTab()
    await flushPromises()
    expect(w.text()).toContain('투자자 매매 데이터가 없습니다')

    mockGet.mockRejectedValue({ response: { status: 500 } })
    w = mountTab()
    await flushPromises()
    expect(w.text()).toContain('불러오지 못했습니다')
    expect(w.text()).not.toContain('데이터가 없습니다')
  })

  it('재현: 장중 집계 조회가 실패해도 일별 표는 보인다', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    mockGet.mockImplementation((url) => url === '/investor/stock/005930'
      ? Promise.resolve(ok({ dailyTrades: days(3, () => ({ foreign: { netBuyAmount: 1 } })) }))
      : Promise.reject(new Error('timeout')))
    const w = mountTab()
    await flushPromises()
    expect(w.findAll('.inv-daily-table tbody tr')).toHaveLength(3)
  })

  it('stockCode 없으면 조회 안 함', async () => {
    mockGet.mockResolvedValue(ok([]))
    mountTab({ stockCode: '' })
    await flushPromises()
    expect(mockGet).not.toHaveBeenCalled()
  })
})
