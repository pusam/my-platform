import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

vi.mock('../../utils/api', () => ({
  tradingIndicatorAPI: {
    getVwap: vi.fn(), detectDivergenceByStock: vi.fn(), getNasdaqFutures: vi.fn(), getSP500Futures: vi.fn(),
    checkGlobalHalt: vi.fn(), getLeadingSectors: vi.fn()
  }
}))

import { tradingIndicatorAPI as api } from '../../utils/api'
import DataFreshness from '../../components/DataFreshness.vue'
import TradingIndicatorsPage from '../TradingIndicatorsPage.vue'

/**
 * 종목 상세 '트레이딩 지표' 탭(2026-12-28).
 * 재현: ① 이미 한 종목을 보고 있는데 종목을 다시 입력해야 했다 ② 서버의 다이버전스 유형(BEARISH_REGULAR·NONE)·신호(SELL·NEUTRAL)를
 * 화면이 몰라 영어 코드가 그대로 나왔고, 신호가 없어도 '고점 상승 / RSI 고점 하락' 고정 그림이 늘 그려졌다 ③ VWAP 과 나스닥 선물 둘만으로
 * '강한 매수 신호. 적극 매수 고려' 라고 했다 ④ 밝은 바탕용 색이 남아 제목이 배경과 같은 색이었다 ⑤ 셋 중 하나만 실패해도 미국 지수가 다 비었다.
 */
const ok = (data) => ({ data: { success: true, data } })
const vwap = (o = {}) => ({ stockCode: '105630', stockName: '한세실업', vwap: 10500, currentPrice: 11000, deviation: 4.76,
  interpretation: '현재가가 하루 평균 체결가보다 4.8% 높습니다.', reliable: true, ...o })
const divergence = (o = {}) => ({ type: 'NONE', signal: 'NEUTRAL', currentPrice: 11000, currentRsi: 58.31,
  interpretation: '최근 40거래일 안에서는 다이버전스가 없습니다.', valid: false, ...o })
const future = (o = {}) => ({ symbol: 'NQ=F', price: 21500.25, changeRate: 0.35, signal: 'NEUTRAL', tradingHalt: false, ...o })
const sector = (name, rate, o = {}) => ({ sectorCode: name, sectorName: name, averageChangeRate: rate, leadingStockCode: '000660',
  leadingStockName: 'SK하이닉스', leadingStockChange: 1.2, ...o })
const sectors = (o = {}) => ({ topSectors: [sector('반도체', 1.5)], bottomSectors: [sector('건설', -0.9)], ...o })

let push
const mountTab = async () => {
  const w = mount(TradingIndicatorsPage, { props: { stockCode: '105630' }, global: { mocks: { $router: { push } } } })
  await flushPromises()
  return w
}

beforeEach(() => {
  push = vi.fn()
  vi.spyOn(console, 'error').mockImplementation(() => {})   // 실패를 흉내 낼 때마다 찍히는 줄
  api.getVwap.mockReset().mockResolvedValue(ok(vwap()))
  api.detectDivergenceByStock.mockReset().mockResolvedValue(ok(divergence()))
  api.getNasdaqFutures.mockReset().mockResolvedValue(ok(future()))
  api.getSP500Futures.mockReset().mockResolvedValue(ok(future({ symbol: 'ES=F', price: 6010.5, changeRate: -0.12 })))
  api.checkGlobalHalt.mockReset().mockResolvedValue(ok({ shouldHaltBuying: false, message: '✅ 나스닥 선물 기준 악재 신호 없음' }))
  api.getLeadingSectors.mockReset().mockResolvedValue(ok(sectors()))
})
afterEach(() => { vi.useRealTimers() })

describe('이 종목', () => {
  it('재현: 종목을 다시 입력하지 않아도 보고 있는 종목의 값을 불러온다', async () => {
    const w = await mountTab()
    expect(api.getVwap).toHaveBeenCalledWith('105630')
    expect(api.detectDivergenceByStock).toHaveBeenCalledWith('105630', 40)
    expect(w.find('[data-test="vwap"]').text()).toMatch(/10,500원[\s\S]*현재가 11,000원[\s\S]*\+4\.76%/)
    expect(w.find('[data-test="vwap"]').text()).not.toMatch(/장 초반/)   // 서버 이름은 reliable — isReliable 로 읽으면 늘 떴다(2026-10-19)
  })

  it('재현: 다이버전스는 한국어로 — 서버 코드가 그대로 나오지 않고, 없으면 그림도 없다', async () => {
    let w = await mountTab()
    let box = w.find('[data-test="divergence"]')
    expect(box.text()).toMatch(/없음/)
    expect(box.text()).toMatch(/RSI\(14\) 58\.3/)
    expect(w.html()).not.toMatch(/NEUTRAL|NONE|개념 예시/)
    expect(box.find('svg').exists()).toBe(false)

    api.detectDivergenceByStock.mockResolvedValue(ok(divergence({ type: 'BEARISH_REGULAR', signal: 'SELL', valid: true,
      interpretation: '주가는 12거래일 전 고점(10,800원)보다 높은데 RSI 는 71.2 → 63.0 로 낮아졌습니다.' })))
    w = await mountTab()
    box = w.find('[data-test="divergence"]')
    expect(box.text()).toMatch(/하락 다이버전스/)
    expect(w.html()).not.toMatch(/BEARISH|SELL/)

    api.detectDivergenceByStock.mockResolvedValue(ok(divergence({ type: 'BULLISH_REGULAR', signal: 'STRONG_BUY', valid: true })))
    w = await mountTab()
    expect(w.find('[data-test="divergence"]').text()).toMatch(/상승 다이버전스/)
  })

  it('일봉을 못 받은 것은 없음이 아니다', async () => {
    api.detectDivergenceByStock.mockResolvedValue(ok(divergence({ type: null, currentRsi: null, interpretation: '일봉을 받지 못했습니다.' })))
    const text = (await mountTab()).find('[data-test="divergence"]').text()
    expect(text).toMatch(/일봉을 받지 못했습니다/)
    expect(text).not.toMatch(/없음/)
  })

  it('VWAP — 값이 없으면 이유를, 장 초반이면 표본이 적다고 말한다', async () => {
    api.getVwap.mockResolvedValue(ok(vwap({ vwap: null, deviation: null, interpretation: '아직 체결이 없습니다', reliable: false })))
    let box = (await mountTab()).find('[data-test="vwap"]')
    expect(box.text()).toMatch(/아직 체결이 없습니다/)
    expect(box.text()).not.toMatch(/원|장 초반/)

    api.getVwap.mockResolvedValue(ok(vwap({ reliable: false })))
    box = (await mountTab()).find('[data-test="vwap"]')
    expect(box.text()).toMatch(/장 초반/)
  })

  it('재현: 조회 실패가 조용히 사라지지 않는다 — 말하고, 다시 시도할 수 있다', async () => {
    api.getVwap.mockRejectedValue(new Error('x'))
    const w = await mountTab()
    const box = w.find('[data-test="vwap"]')
    expect(box.text()).toMatch(/불러오지 못했습니다/)
    api.getVwap.mockResolvedValue(ok(vwap()))
    await box.find('button').trigger('click')
    await flushPromises()
    expect(w.find('[data-test="vwap"]').text()).toMatch(/10,500원/)
  })

  it('비교 기간을 바꾸면 그 기간으로 다시 본다', async () => {
    const w = await mountTab()
    await w.find('[data-test="divergence"] select').setValue(60)
    await flushPromises()
    expect(api.detectDivergenceByStock).toHaveBeenLastCalledWith('105630', 60)
  })

  it('재현: 기간을 바꾼 뒤 늦게 온 앞 기간의 답은 버린다 — 60거래일을 골랐는데 40거래일 글이 남았다', async () => {
    let answerFirst
    api.detectDivergenceByStock.mockImplementationOnce(() => new Promise(r => { answerFirst = r }))
    const w = await mountTab()
    api.detectDivergenceByStock.mockResolvedValue(ok(divergence({ interpretation: '최근 60거래일 안에서는 다이버전스가 없습니다.' })))
    await w.find('[data-test="divergence"] select').setValue(60)
    await flushPromises()
    answerFirst(ok(divergence()))
    await flushPromises()
    expect(w.find('[data-test="divergence"]').text()).toMatch(/최근 60거래일 안에서는/)
  })
})

describe('판단은 결론 카드 하나', () => {
  it('재현: 매수·매도 지시와 종합 점수를 만들지 않는다', async () => {
    api.detectDivergenceByStock.mockResolvedValue(ok(divergence({ type: 'BEARISH_REGULAR', signal: 'STRONG_SELL', valid: true, interpretation: 'x' })))
    const w = await mountTab()
    expect(w.text()).not.toMatch(/강력 매수|강력 매도|매수 신호|매도 신호|적극 매수|분할 매수/)
    expect(w.text()).toMatch(/결론 카드/)
    expect(w.findAll('h2').map(h => h.text())).not.toContain('종합 분석')
    expect(readFileSync(join(process.cwd(), 'src/utils/api.js'), 'utf8')).not.toMatch(/trading-indicators\/comprehensive/)
  })
})

describe('미국 지수 · 섹터', () => {
  it('재현: 하나가 실패해도 나머지는 보인다', async () => {
    api.getSP500Futures.mockRejectedValue(new Error('x'))
    const w = await mountTab()
    expect(w.find('[data-test="nasdaq"]').text()).toMatch(/21,500\.25[\s\S]*\+0\.35%/)
    expect(w.find('[data-test="sp500"]').text()).toMatch(/불러오지 못했습니다/)
    expect(w.find('[data-test="halt"]').text()).toMatch(/악재 신호 없음/)
  })

  it('악재 필터를 못 받았으면 확인 불가 — 신호 없음이 아니다', async () => {
    api.checkGlobalHalt.mockRejectedValue(new Error('x'))
    const text = (await mountTab()).find('[data-test="halt"]').text()
    expect(text).toMatch(/확인 불가/)
    expect(text).not.toMatch(/악재 신호 없음/)
  })

  it('나스닥 선물이 매수 보류 기준에 닿으면 말한다 — 등락률을 모르면 + 를 붙이지 않는다', async () => {
    api.getNasdaqFutures.mockResolvedValue(ok(future({ changeRate: -1.2, tradingHalt: true })))
    expect((await mountTab()).find('[data-test="nasdaq"]').text()).toMatch(/-1\.20%[\s\S]*매수 보류/)   // 서버 이름은 tradingHalt
    api.getNasdaqFutures.mockResolvedValue(ok(future()))
    expect((await mountTab()).find('[data-test="nasdaq"]').text()).not.toMatch(/매수 보류/)
    api.getNasdaqFutures.mockResolvedValue(ok(future({ price: null, changeRate: null })))
    const text = (await mountTab()).find('[data-test="nasdaq"]').text()
    expect(text).not.toMatch(/\+|%|NaN|undefined/)
  })

  it("하락장의 상위 섹터도 부호대로 — 섹터가 다 내린 날 '가장 많이 오른 종목 -1.30%' 라고 하지 않는다. 종목은 눌러서 볼 수 있다", async () => {
    api.getLeadingSectors.mockResolvedValue(ok(sectors({ topSectors: [sector('반도체', -0.85, { leadingStockChange: -0.3 })] })))
    const w = await mountTab()
    const top = w.find('[data-test="sector-top"]')
    expect(top.text()).toMatch(/반도체\s*-0\.85%/)
    expect(top.find('.ti-down').exists()).toBe(true)
    expect(top.text()).not.toMatch(/대장주|가장 많이 오른/)
    expect(top.text()).toMatch(/등락률이 가장 높은 종목\s*SK하이닉스\s*-0\.30%/)
    await top.find('button').trigger('click')
    expect(push).toHaveBeenCalledWith('/stock/000660')
  })

  it('재현: 섹터를 못 받으면 불러오는 중으로 남지 않는다 — 빈 목록도 실패다', async () => {
    for (const answer of [() => Promise.reject(new Error('x')), () => Promise.resolve(ok({ topSectors: [], bottomSectors: [], interpretation: '섹터 분석 실패: x' }))]) {
      api.getLeadingSectors.mockImplementation(answer)
      const text = (await mountTab()).find('[data-test="sectors"]').text()
      expect(text).toMatch(/불러오지 못했습니다/)
      expect(text).not.toMatch(/불러오는 중|섹터 분석 실패/)
    }
  })
})

describe('갱신', () => {
  it('재현: 하나도 못 받았으면 갱신 시각을 찍지 않는다', async () => {
    for (const f of [api.getVwap, api.detectDivergenceByStock, api.getNasdaqFutures, api.getSP500Futures, api.checkGlobalHalt, api.getLeadingSectors]) f.mockRejectedValue(new Error('x'))
    const w = await mountTab()
    expect(w.findComponent(DataFreshness).props('lastUpdated')).toBe(null)
    api.getVwap.mockResolvedValue(ok(vwap()))
    w.findComponent(DataFreshness).vm.$emit('refresh')
    await flushPromises()
    expect(w.findComponent(DataFreshness).props('lastUpdated')).toBeInstanceOf(Date)
  })

  it('60초마다 다시 읽고, 화면을 떠나면 멈춘다', async () => {
    vi.useFakeTimers()
    const w = mount(TradingIndicatorsPage, { props: { stockCode: '105630' }, global: { mocks: { $router: { push } } } })
    await vi.advanceTimersByTimeAsync(60_000)
    expect(api.getVwap).toHaveBeenCalledTimes(2)
    expect(api.detectDivergenceByStock).toHaveBeenCalledTimes(1)   // 일봉은 1분마다 바뀌지 않는다
    w.unmount()
    await vi.advanceTimersByTimeAsync(180_000)
    expect(api.getVwap).toHaveBeenCalledTimes(2)
  })
})

describe('색', () => {
  it('재현: 밝은 바탕용 색을 쓰지 않는다 — 제목이 배경과 같은 색이었다', () => {
    const style = readFileSync(join(process.cwd(), 'src/views/TradingIndicatorsPage.vue'), 'utf8').split('<style')[1]
    expect(style).not.toMatch(/#f[0-9a-f]f[0-9a-f]f[0-9a-f]\b|#fff\b|white|#(?:fef|ecf|eff|f0f|fff)[0-9a-f]{3}\b/i)
    expect(style).not.toMatch(/h2[^}]*--text-on-accent/)
  })
})
