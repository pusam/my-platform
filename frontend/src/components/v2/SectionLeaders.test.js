import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'

vi.mock('../../utils/api', () => ({
  recommendationAPI: { getLeaders: vi.fn() },
  stockAPI: { getStockPrice: vi.fn() }
}))

import SectionLeaders from './SectionLeaders.vue'
import { recommendationAPI, stockAPI } from '../../utils/api'
import { todayKstIso } from '../../utils/stockFormat'
import { LEADERS_LIST_BASIS } from '../../utils/marketDataLabels'

// 11/18 운영 자료로 뽑아 본 표본(11/17 기준 값) — 1위 SK하이닉스 · 2위 삼성전자
const LIST = {
  basisDate: '2026-11-18', stale: false, rankedCount: 281, minMarketCapEok: 10000, windowDays: 20,
  netAvailable: true, netFrom: '2026-10-22', netThrough: '2026-11-18',
  items: [
    { rank: 1, stockCode: '000660', stockName: 'SK하이닉스', market: 'KOSPI', marketCapEok: 8000000, closePrice: 1098000,
      avgTradedValueEok: 49484.12, return20d: -10.2, return60d: -26.8, netBuyEok: -63994, netBuyDays: 20,
      per: 4.4, pbr: 2.7 },
    { rank: 2, stockCode: '005930', stockName: '삼성전자', market: 'KOSPI', marketCapEok: 11200000, closePrice: 190300,
      avgTradedValueEok: 37847.5, return20d: -10.0, return60d: null, netBuyEok: 1234.4, netBuyDays: 12,
      per: -21.3, pbr: 0.98 },
    { rank: 3, stockCode: '009150', stockName: '삼성전기', market: 'KOSPI', marketCapEok: 250000, closePrice: 300000,
      avgTradedValueEok: 5120, return20d: 3.44, return60d: 21.0, netBuyEok: null, netBuyDays: null }
  ]
}

const ok = (data) => ({ data: { success: true, dataAvailable: true, data } })

const mountWith = async (response) => {
  if (response instanceof Error) recommendationAPI.getLeaders.mockRejectedValue(response)
  else recommendationAPI.getLeaders.mockResolvedValue(response)
  const w = mount(SectionLeaders)
  await flushPromises()
  return w
}

/**
 * 발굴 → 👑 주도주 목록(2026-11-19).
 * 만든 까닭: 사용자가 원하는 것은 '저평가 종목'과 '국내 주도주(삼성전자·SK하이닉스 같은)'인데 주도주를 보여 주는 목록이 없었다.
 * 시가총액 1조 원 이상을 20거래일 평균 거래대금 순으로 세운다 — 표시 전용이고 '사라'는 신호가 아니다.
 */
describe('SectionLeaders', () => {
  beforeEach(() => {
    recommendationAPI.getLeaders.mockReset()
  })

  it('재현: 주말에 보는 금요일 목록은 종가가 아니라 저녁 시세라고 말한다', async () => {
    const w = await mountWith(ok({ ...LIST, basisDate: '2026-12-18', closeFinal: false }))
    expect(w.text()).toContain('12.18 저녁 시세 기준')
    expect(w.text()).not.toContain('12.18 종가 기준')
    expect(w.text()).toContain('다음 거래일 아침에 정규장 종가로 다시 계산합니다')
    const monday = await mountWith(ok({ ...LIST, basisDate: '2026-12-18', closeFinal: true }))
    expect(monday.text()).toContain('12.18 종가 기준')
    expect(monday.text()).not.toContain('저녁 시세')
  })

  it('재현(12/30): 장중에도 기준일 종가만 보였다 — 장이 열린 동안엔 지금 시세와 등락, 못 받은 종목은 종가 그대로', async () => {
    recommendationAPI.getLeaders.mockResolvedValue(ok(LIST))
    stockAPI.getStockPrice.mockReset()
    stockAPI.getStockPrice.mockImplementation(async (code) => {
      if (code === '009150') throw new Error('timeout')
      return { data: { data: { currentPrice: code === '000660' ? 1120000 : 189000, changeRate: code === '000660' ? 2.0 : -0.68, volume: 10, fetchedAt: todayKstIso() + (code === '000660' ? 'T13:42:00' : 'T13:31:00') } } }
    })
    const w = mount(SectionLeaders, { props: { trading: true } })
    await flushPromises()
    const price = w.findAll('.leaders-price').map((e) => e.text().replace(/\s+/g, ' '))
    expect(price).toEqual(['1,120,000원 +2.0%', '189,000원 -0.7%', '300,000원'])
    expect(w.find('.leaders-foot').text()).toContain('등락률이 붙은 이름 옆 값은 오늘 13:31 이후 시세, 없는 값은 기준일 종가')

    // 장이 닫혀 있으면 부르지 않는다
    stockAPI.getStockPrice.mockClear()
    const closed = await mountWith(ok(LIST))
    expect(stockAPI.getStockPrice).not.toHaveBeenCalled()
    expect(closed.find('.leaders-price').text()).toBe('1,098,000원')
    await closed.setProps({ trading: true })       // 장이 열리면 그때 읽는다
    await flushPromises()
    expect(stockAPI.getStockPrice).toHaveBeenCalledTimes(3)
  })

  it("목록 위에 '이 목록대로 샀다면'을 보인다 — 서버가 재지 않았으면 그 줄이 없다", async () => {
    const performance = { through: '2026-12-24', horizons: [{
      holdingDays: 20, startDays: 3, aheadDays: 0, separateTests: 1, listPct: 8.58, peerPct: 11.34, kospiPct: 9.44,
      firstDay: '2026-11-18', lastDay: '2026-11-24', firstResultDay: '2026-12-17' }] }
    const w = await mountWith({ data: { success: true, dataAvailable: true, data: LIST, performance } })
    expect(w.text().replace(/\s+/g, ' ')).toContain('이 목록대로 샀다면 20거래일 뒤 평균 +8.6% · 1조 원 이상 전체 +11.3% · 코스피 +9.4%')
    const without = await mountWith(ok(LIST))
    expect(without.text()).not.toContain('이 목록대로')
    expect(without.findAll('.leaders-item')).toHaveLength(3)
  })

  it('순위·기준일·값을 보인다 — 금액은 조/억, 등락은 부호와 함께', async () => {
    const w = await mountWith(ok(LIST))
    const text = w.text()
    expect(text).toContain('주도주 TOP 3')
    expect(text).toContain('11.18 종가 기준')
    expect(text).not.toContain('갱신 지연')
    const rows = w.findAll('.leaders-item')
    expect(rows).toHaveLength(3)
    const first = rows[0].text()
    expect(first).toContain('SK하이닉스')
    expect(first).toContain('800조')        // 시가총액 8,000,000억
    expect(first).toContain('1,098,000원')  // 재현(2026-12-30): 자료에 종가가 있는데 화면엔 가격이 없었다
    expect(text).toContain('이름 옆 값은 기준일 종가')
    expect(first).toContain('4.9조')        // 20일 평균 거래대금 49,484억
    expect(first).toContain('-10.2%')
    expect(first).toContain('-26.8%')
    expect(first).toContain('-6.4조')       // 외국인+기관 20거래일 −63,994억
    expect(recommendationAPI.getLeaders).toHaveBeenCalledWith(20)
  })

  it('모르는 값은 0 이 아니라 "-" — 60거래일 전 봉이 없는 종목, 수급 표에 없는 종목', async () => {
    const w = await mountWith(ok(LIST))
    const rows = w.findAll('.leaders-item')
    const samsungCells = rows[1].findAll('.c-num').map(c => c.text())
    expect(samsungCells[4]).toBe('-')                          // 60거래일 등락 모름
    expect(samsungCells[5]).toBe('+1,234억 (12일치)')            // 창(20거래일)보다 적은 날만 있다
    const semcoCells = rows[2].findAll('.c-num').map(c => c.text())
    expect(semcoCells[5]).toBe('-')                            // 수급 표에 행이 없다
    expect(rows[2].findAll('.c-num')[5].classes()).not.toContain('positive')
    expect(rows[2].findAll('.c-num')[5].classes()).not.toContain('negative')
  })

  it('재현: 주도주가 싼지 비싼지 보인다 — PER·PBR 한 칸, 적자는 "적자", 모르면 "-"', async () => {
    const w = await mountWith(ok(LIST))
    expect(w.find('.leaders-head').text()).toContain('PER · PBR')
    const cell = (i) => w.findAll('.leaders-item')[i].findAll('.c-num')[1]
    expect(cell(0).text()).toBe('4.4배 · 2.70배')
    expect(cell(1).text()).toBe('적자 · 0.98배')       // 음수 PER 은 배수가 아니라 적자다
    expect(cell(2).text()).toBe('- · -')              // 재무 행이 없다
    expect(cell(0).attributes('data-label')).toBe('PER · PBR')
    // 무엇으로 나눈 값인지 — 화면 아래 설명
    expect(w.find('.leaders-foot').text()).toContain('PER 은 최근 4분기 이익')
    expect(w.find('.leaders-foot').text()).toContain('PBR 은 최근 분기 자본')
  })

  it('오른 값은 positive, 내린 값은 negative 로 칠한다', async () => {
    const w = await mountWith(ok(LIST))
    const cells = w.findAll('.leaders-item')[2].findAll('.c-num')
    expect(cells[3].classes()).toContain('positive')    // +3.4%
    expect(cells[3].text()).toBe('+3.4%')
    expect(w.findAll('.leaders-item')[0].findAll('.c-num')[3].classes()).toContain('negative')
  })

  it('줄을 누르면 그 종목을 연다', async () => {
    const w = await mountWith(ok(LIST))
    await w.findAll('.leaders-item')[1].trigger('click')
    expect(w.emitted('open-stock')).toEqual([['005930']])
  })

  it('무엇으로 세웠는지·사라는 신호가 아니라는 것·성과 검증 전이라는 문구를 보인다', async () => {
    const w = await mountWith(ok(LIST))
    expect(w.text()).toContain(LEADERS_LIST_BASIS)
    expect(LEADERS_LIST_BASIS).toContain('시가총액 1조 원 이상')
    expect(LEADERS_LIST_BASIS).toContain('20거래일 평균 거래대금')
    expect(LEADERS_LIST_BASIS).toContain('사라는 신호가 아니')
    expect(LEADERS_LIST_BASIS).toContain('검증 전')
    expect(w.text()).toContain('순위를 매긴 281종목 중 위 3개')
    // 폰에선 머리 줄이 없다 — 하루 거래·순매수가 며칠 값인지는 아래 문장이 말한다(2026-12-28)
    expect(w.find('.leaders-foot').text()).toContain('하루 거래는 20거래일 평균')
    expect(w.find('.leaders-foot').text()).toContain('외국인+기관 20거래일')
  })

  it('갱신이 이틀 넘게 밀렸으면 기준일 옆에 "갱신 지연"', async () => {
    const w = await mountWith(ok({ ...LIST, stale: true }))
    expect(w.text()).toContain('11.18 종가 기준 · 갱신 지연')
    expect(w.find('.leaders-basis-date').classes()).toContain('stale')
  })

  it('수급 표가 기준일보다 앞에서 끝나면 머리말에 그 날짜를 적고, 표를 못 읽었으면 조회 실패라고 적는다', async () => {
    const early = await mountWith(ok({ ...LIST, netThrough: '2026-11-17' }))
    expect(early.find('.leaders-head').text()).toContain('외국인+기관 20거래일(11.17까지)')

    const failed = await mountWith(ok({ ...LIST, netAvailable: false, netThrough: null }))
    expect(failed.find('.leaders-head').text()).toContain('외국인+기관(조회 실패)')
  })

  it('아직 한 번도 계산하지 않았으면 그렇게 말한다 — 조회 실패와 구분', async () => {
    const w = await mountWith(ok({ basisDate: null, stale: false, rankedCount: 0, items: [] }))
    expect(w.text()).toContain('아직 계산하지 않았습니다')
    expect(w.text()).not.toContain('불러오지 못했습니다')
    expect(w.findAll('.leaders-item')).toHaveLength(0)
  })

  it('재현 방지: 서버가 조회 실패(dataAvailable=false)라고 하면 "계산 전"이 아니라 "불러오지 못했습니다"', async () => {
    const w = await mountWith({ data: { success: false, dataAvailable: false } })
    expect(w.text()).toContain('주도주 목록을 불러오지 못했습니다')
    expect(w.text()).not.toContain('아직 계산하지 않았습니다')
  })

  it('네트워크 실패도 "불러오지 못했습니다" — 받아 둔 목록이 있으면 그대로 보인다', async () => {
    const failed = await mountWith(new Error('network'))
    expect(failed.text()).toContain('주도주 목록을 불러오지 못했습니다')

    const w = await mountWith(ok(LIST))
    recommendationAPI.getLeaders.mockRejectedValue(new Error('network'))
    expect(await w.vm.load()).toBe(false)
    await flushPromises()
    expect(w.findAll('.leaders-item')).toHaveLength(3)
    expect(w.text()).not.toContain('불러오지 못했습니다')
  })

  it('종목마다 최근 분기 이익을 보이고 아래에 무엇과 견준 값인지 적는다(2026-12-28) — 서버가 주지 않으면 줄이 없다', async () => {
    const quarter = { available: true, byCode: { '000660': { periodEnd: '2026-09-30', operatingProfitEok: 200, yearAgoOperatingProfitEok: 100 } } }
    const w = await mountWith({ data: { success: true, dataAvailable: true, data: LIST, quarter } })
    const rows = w.findAll('.leaders-item')
    expect(rows[0].text().replace(/\s+/g, ' ')).toContain('7~9월 영업이익 1년 전보다 +100%')
    expect(rows[1].find('.quarter-result').exists()).toBe(false)
    expect(w.find('.leaders-foot').text()).toContain('분기 이익은 최근 분기를 1년 전 같은 분기와 견준 값(공시)')

    const old = await mountWith(ok(LIST))
    expect(old.find('.quarter-result').exists()).toBe(false)
    expect(old.find('.leaders-foot').text()).not.toContain('분기 이익은')
  })
})
