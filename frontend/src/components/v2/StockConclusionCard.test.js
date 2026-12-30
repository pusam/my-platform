import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import StockConclusionCard from './StockConclusionCard.vue'
import apiClient from '../../utils/api'

vi.mock('../../utils/api', () => ({
  default: { get: vi.fn() }
}))

const conclusionData = {
  stockCode: '005930',
  stockName: '삼성전자',
  level: 'STRONG_BUY',
  headline: '단기 모멘텀 + 다수 시그널 합의 — 매수 적기로 평가.',
  guidance: '밸류(저평가)도 양호 — 전량 진입 고려.',
  conflictNote: null,
  factors: [
    { key: 'total', label: '종합 점수', dimension: 'MID', score: 80, verdict: 'POSITIVE', note: '5카테고리 합산' },
    { key: 'supplyDemand', label: '수급', dimension: 'SHORT', score: 16, verdict: 'POSITIVE', note: '외국인/기관 순매수 추세 · 근거: 외국인3일연속(초기)' }
  ],
  tradePlan: {
    basePrice: 70000,
    stopLossPct: -3,
    targetPct: 5,
    stopLossPrice: 67900,
    targetPrice: 73500,
    avgMfePct: 4.12,
    avgMaePct: -2.57,
    mfeMaeSampleCount: 12
  },
  dataAt: new Date().toISOString(),
  dataAvailable: true,
  currentlyValid: true
}

const accuracyResponse = {
  data: { success: true, data: { stats: [
    { signalType: 'STRONG_BUY', totalSignals: 20, hitCount: 13, hitRate: 65, avgPctChange: 1.8 }
  ] } }
}

// accuracy-by-band — 현재 산식 표본(2026-10-01): 등급별 성적(typeStats)·점수대(bands)·시작일을 한 번에 준다
const bandResponse = {
  data: { success: true, data: { sampleStatus: 'CONFIRMED', sampleSince: '2026-10-05', since: '2026-10-05',
    typeStats: [{ signalType: 'STRONG_BUY', totalSignals: 20, hitCount: 13, hitRate: 65, avgPctChange: 1.8 }],
    bands: [
    { band: '55~64', scoreFrom: 55, scoreTo: 64, totalSignals: 0, hitCount: 0, hitRate: 0 },
    { band: '75~84', scoreFrom: 75, scoreTo: 84, totalSignals: 9, hitCount: 6, hitRate: 66.67 }
  ] } }
}

function stubApi(conclusion = conclusionData, catalyst = null) {
  apiClient.get.mockImplementation((url) => {
    if (url.includes('/conclusion')) return Promise.resolve({ data: { success: true, data: conclusion } })
    if (url.includes('/catalyst')) return Promise.resolve({ data: { success: true, data: catalyst } })
    if (url.includes('accuracy-by-band')) return Promise.resolve(bandResponse)
    if (url.includes('accuracy')) return Promise.resolve(accuracyResponse)
    return Promise.resolve({ data: { success: false } })
  })
}

async function mountCard() {
  const wrapper = mount(StockConclusionCard, {
    props: { stockCode: '005930' },
    global: { stubs: { BuyChecklistModal: true } }
  })
  await flushPromises()
  return wrapper
}

describe('StockConclusionCard — 매매 계획 / 조건부 적중률', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('tradePlan 있으면 진입/손절/목표가를 숫자로 표시', async () => {
    stubApi()
    const w = await mountCard()
    const plan = w.find('.trade-plan')
    expect(plan.exists()).toBe(true)
    expect(plan.text()).toContain('진입 70,000원')
    expect(plan.text()).toContain('67,900원 (-3%)')
    expect(plan.text()).toContain('73,500원 (+5%)')
  })

  it('진입 위치: OVERHEATED → 🔴 과열 구간 라인(RSI·5일 병기)', async () => {
    stubApi({ ...conclusionData, entryPosition: { zone: 'OVERHEATED', text: '과열 구간: RSI 78 · 5일 +18%' } })
    const w = await mountCard()
    const ep = w.find('.entry-position')
    expect(ep.exists()).toBe(true)
    expect(ep.classes()).toContain('ep-overheated')
    expect(ep.text()).toContain('🔴')
    expect(ep.text()).toContain('과열 구간: RSI 78')
  })

  it('진입 위치: PULLBACK → 🟢 눌림 구간(지지선 거리)', async () => {
    stubApi({ ...conclusionData, entryPosition: { zone: 'PULLBACK', text: '눌림 구간: 지지선 +1.1%' } })
    const w = await mountCard()
    const ep = w.find('.entry-position')
    expect(ep.classes()).toContain('ep-pullback')
    expect(ep.text()).toContain('🟢')
    expect(ep.text()).toContain('눌림 구간')
  })

  it('진입 위치: entryPosition null → 라인 미렌더(§4c)', async () => {
    stubApi()   // 기본 conclusionData 엔 entryPosition 없음
    const w = await mountCard()
    expect(w.find('.entry-position').exists()).toBe(false)
  })

  it('MFE/MAE 실측 라인 — 표본 수 + 평균 최고/최저 변동폭', async () => {
    stubApi()
    const w = await mountCard()
    const mfe = w.find('.tp-mfe')
    expect(mfe.exists()).toBe(true)
    expect(mfe.text()).toContain('12건')
    expect(mfe.text()).toContain('+4.12%')
    expect(mfe.text()).toContain('-2.57%')
  })

  it('basePrice null 이면 % 만 표시 (가격 미조회 폴백)', async () => {
    stubApi({
      ...conclusionData,
      tradePlan: { ...conclusionData.tradePlan, basePrice: null, stopLossPrice: null, targetPrice: null }
    })
    const w = await mountCard()
    const plan = w.find('.trade-plan')
    expect(plan.text()).toContain('손절 -3%')
    expect(plan.text()).toContain('목표 +5%')
    expect(plan.text()).not.toContain('진입')
  })

  it('tradePlan null (WAIT 등) 이면 매매 계획 블록 미표시', async () => {
    stubApi({ ...conclusionData, level: 'WAIT', tradePlan: null })
    const w = await mountCard()
    expect(w.find('.trade-plan').exists()).toBe(false)
  })

  it('ATR 참고 줄 — 손절/목표 아래 unverified 병기(검증 전 명시), 기본 계획과 별개', async () => {
    stubApi({
      ...conclusionData,
      tradePlan: { ...conclusionData.tradePlan, atrStopPct: -7.5, atrTargetPct: 12.5 }
    })
    const w = await mountCard()
    const atr = w.find('.tp-atr')
    expect(atr.exists()).toBe(true)
    expect(atr.text()).toContain('변동성(ATR) 기준')
    expect(atr.text()).toContain('-7.5%')
    expect(atr.text()).toContain('+12.5%')
    expect(atr.text()).toContain('검증 전')
    // 기본 계획 줄은 그대로
    expect(w.find('.trade-plan').text()).toContain('67,900원 (-3%)')
  })

  it('ATR 미산출(null, §4c) 이면 ATR 참고 줄 미렌더', async () => {
    stubApi({
      ...conclusionData,
      tradePlan: { ...conclusionData.tradePlan, atrStopPct: null, atrTargetPct: null }
    })
    const w = await mountCard()
    expect(w.find('.tp-atr').exists()).toBe(false)
    expect(w.find('.trade-plan').exists()).toBe(true)
  })

  it('점수대(75~84) 구간 적중률을 적중률 라인에 병기', async () => {
    stubApi()
    const w = await mountCard()
    const band = w.find('.acc-detail.band')
    expect(band.exists()).toBe(true)
    expect(band.text()).toContain('75~84')
    expect(band.text()).toContain('66.67%')
    expect(band.text()).toContain('9건')
  })

  // ── 2026-10-01 감사: 적중률·MFE/MAE 는 현재 산식 표본(경계 이후·교정 D+3)만 ──
  function stubWith(band, conclusion = conclusionData) {
    apiClient.get.mockImplementation((url) => {
      if (url.includes('/conclusion')) return Promise.resolve({ data: { success: true, data: conclusion } })
      if (url.includes('/catalyst')) return Promise.resolve({ data: { success: true, data: null } })
      if (url.includes('accuracy-by-band')) return Promise.resolve({ data: { success: true, data: band } })
      if (url.includes('accuracy')) return Promise.resolve(accuracyResponse)   // 레거시 — 쓰면 안 된다
      return Promise.resolve({ data: { success: false } })
    })
  }

  it('표본 시작일 미정이면 적중률 줄은 "검증 중" — 레거시 30일 적중률을 쓰지 않는다', async () => {
    stubWith({ sampleStatus: 'UNSET', sampleSince: null, since: null, typeStats: [], bands: [] })
    const w = await mountCard()
    expect(w.find('.accuracy-line').text()).toContain('검증 중')
    expect(w.text()).not.toContain('65%')   // 레거시 30일 적중률(이전 산식·배치 시점 가격)
    expect(apiClient.get.mock.calls.map(c => c[0])).not.toContain('/signal-outcomes/accuracy')
  })

  it('현재 산식 등급별 성적과 시작일을 적중률 줄에 쓴다', async () => {
    stubWith({ sampleStatus: 'CONFIRMED', sampleSince: '2026-10-05', since: '2026-10-05',
      typeStats: [{ signalType: 'STRONG_BUY', totalSignals: 11, hitCount: 6, hitRate: 54.55, avgPctChange: 0.8 }],
      bands: [{ band: '75~84', scoreFrom: 75, scoreTo: 84, totalSignals: 9, hitCount: 6, hitRate: 66.67 }] })
    const w = await mountCard()
    const line = w.find('.accuracy-line').text()
    expect(line).toContain('54.55%')
    expect(line).toContain('6/11건')
    expect(line).toContain('2026-10-05~')
    expect(line).not.toContain('65%')
  })

  it('MFE/MAE 현재 산식 표본이 없으면 "검증 중" — 옛 값으로 채우지 않는다', async () => {
    const c = { ...conclusionData, tradePlan: { ...conclusionData.tradePlan,
      avgMfePct: null, avgMaePct: null, mfeMaeSampleCount: 0, mfeMaeSampleSince: null, mfeMaeSampleStatus: 'UNSET' } }
    stubWith({ sampleStatus: 'UNSET', since: null, typeStats: [], bands: [] }, c)
    const w = await mountCard()
    const mfe = w.find('.tp-mfe')
    expect(mfe.exists()).toBe(true)
    expect(mfe.text()).toContain('검증 중')
    expect(mfe.text()).not.toContain('%')
  })

  it('타이트 계획(targetPct=3) 이면 타이트 라벨 표시', async () => {
    stubApi({
      ...conclusionData,
      tradePlan: { ...conclusionData.tradePlan, stopLossPct: -2, targetPct: 3, stopLossPrice: 68600, targetPrice: 72100 }
    })
    const w = await mountCard()
    expect(w.find('.tp-basis').text()).toContain('타이트')
  })

  it('factor 근거 텍스트(· 근거: ...) 렌더', async () => {
    stubApi()
    const w = await mountCard()
    expect(w.text()).toContain('근거: 외국인3일연속(초기)')
  })

  it('재료 배지(V31) — 호재면 헤드라인 아래 표시', async () => {
    stubApi(conclusionData, {
      catalystType: 'ORDER_WIN', typeLabel: '수주', direction: 'POSITIVE', summary: '2조원 공급계약'
    })
    const w = await mountCard()
    const line = w.find('.catalyst-line')
    expect(line.exists()).toBe(true)
    expect(line.text()).toContain('재료: 수주(호재)')
    expect(line.text()).toContain('2조원 공급계약')
    expect(line.classes()).toContain('cat-positive')
  })

  it('재료 NONE/null 이면 배지 미표시', async () => {
    stubApi(conclusionData, { catalystType: 'NONE', direction: 'NONE' })
    const w = await mountCard()
    expect(w.find('.catalyst-line').exists()).toBe(false)
  })
})

describe('StockConclusionCard — F4 과거 스냅샷 표시(2026-09-17 감사)', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    apiClient.get.mockImplementation((url) => {
      if (url.includes('/conclusion')) return Promise.resolve({ data: { success: true, data: staleConclusion } })
      if (url.includes('accuracy-by-band')) return Promise.resolve(bandResponse)
      if (url.includes('/signal-outcomes/accuracy')) return Promise.resolve(accuracyResponse)
      return Promise.resolve({ data: { success: true, data: null } })
    })
  })

  const staleConclusion = {
    ...conclusionData,
    level: 'WAIT',
    headline: '과거 스냅샷(2026-09-11 기준)의 판단은 STRONG_BUY 였습니다 — 현재 매수 권고가 아닙니다.',
    guidance: '최신 추천 스냅샷이 생기면 다시 판단합니다.',
    tradePlan: null,
    entryPosition: null,
    currentlyValid: false,
    staleReason: '2026-09-11 기준 스냅샷 — 이후 추천에 포함되지 않아 현재 판단에 쓸 수 없습니다.',
    dataSessionDate: '2026-09-11'
  }

  it('과거 스냅샷이면 기준일과 사유를 먼저 보여준다', async () => {
    const w = mount(StockConclusionCard, { props: { stockCode: '005930' } })
    await flushPromises()

    const banner = w.find('.stale-banner')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('2026-09-11')
    expect(banner.text()).toContain('현재 매수 권고가 아닙니다')
  })

  it('과거 스냅샷이면 매매계획을 렌더하지 않는다 — 오늘 목표가를 만들지 않는다', async () => {
    const w = mount(StockConclusionCard, { props: { stockCode: '005930' } })
    await flushPromises()

    expect(w.text()).not.toContain('목표가')
    expect(w.find('.entry-position').exists()).toBe(false)
  })

  it('신선도 신호등은 경과 분이 아니라 백엔드 판정을 따른다 — 주말에도 유효하면 빨간불이 아니다', async () => {
    apiClient.get.mockImplementation((url) => {
      if (url.includes('/conclusion')) {
        // 사흘 전(주말 낀) 스냅샷이지만 백엔드가 "현재 유효"로 판정한 경우
        const old = { ...conclusionData, currentlyValid: true,
          dataAt: new Date(Date.now() - 3 * 24 * 3600 * 1000).toISOString() }
        return Promise.resolve({ data: { success: true, data: old } })
      }
      if (url.includes('accuracy-by-band')) return Promise.resolve(bandResponse)
      if (url.includes('/signal-outcomes/accuracy')) return Promise.resolve(accuracyResponse)
      return Promise.resolve({ data: { success: true, data: null } })
    })

    const w = mount(StockConclusionCard, { props: { stockCode: '005930' } })
    await flushPromises()

    expect(w.find('.freshness-dot').classes()).toContain('fresh-good')
    expect(w.find('.stale-banner').exists()).toBe(false)
  })

  it('currentlyValid 필드가 없는 옛 응답은 과거로 표시하지 않는다 — 하위호환', async () => {
    apiClient.get.mockImplementation((url) => {
      if (url.includes('/conclusion')) {
        const legacy = { ...conclusionData }
        delete legacy.currentlyValid
        return Promise.resolve({ data: { success: true, data: legacy } })
      }
      if (url.includes('accuracy-by-band')) return Promise.resolve(bandResponse)
      if (url.includes('/signal-outcomes/accuracy')) return Promise.resolve(accuracyResponse)
      return Promise.resolve({ data: { success: true, data: null } })
    })

    const w = mount(StockConclusionCard, { props: { stockCode: '005930' } })
    await flushPromises()

    expect(w.find('.stale-banner').exists()).toBe(false)
  })
})

// 2026-10-07 에코프로: 스냅샷이 아예 없는 종목인데 '⏳ 과거 스냅샷 — 현재 매수 권고가 아닙니다' 배너가 '스냅샷에 포함되지 않은
// 종목' 안내와 함께 떴다 — 서버는 스냅샷이 없을 때도 currentlyValid=false(+dataAvailable=false)를 준다
describe('StockConclusionCard — 스냅샷 없음', () => {
  const none = { stockCode: '086520', stockName: '', level: 'WAIT',
    headline: '최근 7일 동안 매수 후보에 든 적이 없는 종목입니다.',
    guidance: '사라는 뜻도, 사지 말라는 뜻도 아닙니다.',
    factors: [], dataAt: null, dataAvailable: false, currentlyValid: false }

  it('재현: 스냅샷이 없으면 과거 스냅샷 배너를 띄우지 않는다', async () => {
    stubApi(none)
    const w = await mountCard()
    expect(w.text()).toContain('매수 후보에 든 적이 없는')
    expect(w.find('.stale-banner').exists()).toBe(false)
    expect(w.text()).not.toContain('과거 스냅샷')
  })

  // 2026-12-28: 저평가·주도주 목록에서 연 종목은 대부분 매수 후보에 든 적이 없는데, 카드 맨 앞이 '⚪ 관망'이라 사지 말라는 판정처럼 읽혔다
  it('재현: 판정이 없는 것을 관망이라 하지 않는다 — 스냅샷 기준 설명도 없다', async () => {
    stubApi(none)
    const w = await mountCard()
    expect(w.find('.level-label').text()).toBe('판정 없음')
    expect(w.text()).not.toContain('관망')
    expect(w.find('.conclusion-card').classes()).toContain('level-none')
    expect(w.find('.source-caption').exists()).toBe(false)
  })

  it('스냅샷이 있는 관망은 그대로 관망이다', async () => {
    stubApi({ ...conclusionData, level: 'WAIT', dataAvailable: true })
    const w = await mountCard()
    expect(w.find('.level-label').text()).toBe('관망')
    expect(w.find('.source-caption').exists()).toBe(true)
  })
})

// 2026-10-19: 종목을 바꾸면 이전 종목 결론·재료 요청을 버리지 않아, 그 응답이 늦게 오면 새 종목 카드를 덮었다
// (이전 종목 결론이 받아들여지면 그 종목 재료까지 다시 요청했다)
describe('StockConclusionCard — 종목 전환', () => {
  it('재현: 늦게 온 이전 종목 결론·재료가 새 종목 카드를 덮지 않는다', async () => {
    const pending = {}
    apiClient.get.mockImplementation((url) => {
      if (url.includes('accuracy-by-band')) return Promise.resolve(bandResponse)
      return new Promise((resolve) => { pending[url] = resolve })
    })
    const w = mount(StockConclusionCard, { props: { stockCode: '000660' }, global: { stubs: { BuyChecklistModal: true } } })
    await w.setProps({ stockCode: '005930' })

    pending['/stock/005930/conclusion']({ data: { success: true, data: { ...conclusionData, headline: '새 종목 결론' } } })
    await flushPromises()
    pending['/stock/005930/catalyst']({ data: { success: true, data: {
      catalystType: 'CONTRACT', direction: 'POSITIVE', typeLabel: '수주', summary: '새 종목 재료' } } })
    await flushPromises()
    pending['/stock/000660/conclusion']({ data: { success: true, data: {
      ...conclusionData, stockCode: '000660', stockName: 'SK하이닉스', headline: '이전 종목 결론' } } })
    await flushPromises()
    pending['/stock/000660/catalyst']?.({ data: { success: true, data: {
      catalystType: 'RIGHTS_ISSUE', direction: 'NEGATIVE', typeLabel: '유상증자', summary: '이전 종목 재료' } } })
    await flushPromises()

    expect(w.text()).toContain('새 종목 결론')
    expect(w.text()).not.toContain('이전 종목 결론')
    expect(w.text()).toContain('새 종목 재료')
    expect(w.text()).not.toContain('이전 종목 재료')
  })

  it('재현: 새 종목을 읽는 동안 이전 종목 결론을 보이지 않는다', async () => {
    stubApi()
    const w = await mountCard()
    expect(w.text()).toContain(conclusionData.headline)
    apiClient.get.mockImplementation((url) =>
      url.includes('accuracy-by-band') ? Promise.resolve(bandResponse) : new Promise(() => {}))

    await w.setProps({ stockCode: '000660' })
    await flushPromises()

    expect(w.text()).not.toContain(conclusionData.headline)
    expect(w.text()).toContain('결론 분석 중')
  })

  it('재현: 새 종목 결론 조회가 실패하면 이전 종목 결론 대신 "불러오지 못했습니다"', async () => {
    stubApi()
    const w = await mountCard()
    apiClient.get.mockImplementation((url) =>
      url.includes('accuracy-by-band') ? Promise.resolve(bandResponse) : Promise.reject(new Error('boom')))

    await w.setProps({ stockCode: '000660' })
    await flushPromises()

    expect(w.text()).not.toContain(conclusionData.headline)
    expect(w.text()).toContain('결론을 불러오지 못했습니다')
  })
})

// 2026-10-19: 카드는 종목을 바꿀 때만 읽었고 'N분 전'은 받은 순간 한 번 계산됐다 — 페이지를 열어 둔 채 몇 시간이 지나도
// '10분 전'이었고, 그 사이 11:30·14:00·17:00 새 스냅샷·유효 판정(currentlyValid)도 다시 받지 않았다.
describe('StockConclusionCard — 열어 둔 동안', () => {
  afterEach(() => vi.useRealTimers())

  it('재현: 시간이 지나면 "N분 전"이 따라 늘어난다', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(new Date('2026-10-19T11:40:00+09:00'))
    stubApi({ ...conclusionData, dataAt: '2026-10-19T11:30:00+09:00' })
    const w = await mountCard()
    expect(w.find('.conclusion-meta').text()).toContain('10분 전')

    vi.advanceTimersByTime(60 * 60_000)
    await flushPromises()

    expect(w.find('.conclusion-meta').text()).toContain('70분 전')
  })

  it("재현: 연휴 뒤 아침엔 '7059분 전'이 아니라 '4일 전'이라고 한다(2026-12-30)", async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(new Date('2027-01-04T09:09:00+09:00'))
    stubApi({ ...conclusionData, dataAt: '2026-12-30T11:30:00+09:00' })
    const w = await mountCard()
    const meta = w.find('.conclusion-meta')
    expect(meta.text()).toContain('4일 전')
    expect(meta.text()).not.toContain('분 전')
    expect(meta.find('.freshness-dot').attributes('title')).not.toContain('분 전')
  })

  it('재현: 열어 둔 동안 결론을 다시 읽는다(5분마다) — 새 스냅샷이 나오면 바뀐다', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(new Date('2026-10-19T13:58:00+09:00'))
    stubApi({ ...conclusionData, headline: '11:30 스냅샷 결론', dataAt: '2026-10-19T11:30:00+09:00' })
    const w = await mountCard()
    expect(w.text()).toContain('11:30 스냅샷 결론')

    stubApi({ ...conclusionData, headline: '14:00 스냅샷 결론', dataAt: '2026-10-19T14:00:00+09:00' })
    vi.advanceTimersByTime(5 * 60_000)
    await flushPromises()

    expect(w.text()).toContain('14:00 스냅샷 결론')
    expect(w.text()).not.toContain('11:30 스냅샷 결론')
  })

  it('다시 읽기가 실패해도 받아 둔 결론을 지우지 않는다 — 같은 종목이다', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(new Date('2026-10-19T13:58:00+09:00'))
    stubApi({ ...conclusionData, headline: '받아 둔 결론', dataAt: '2026-10-19T11:30:00+09:00' })
    const w = await mountCard()

    apiClient.get.mockImplementation((url) =>
      url.includes('accuracy-by-band') ? Promise.resolve(bandResponse) : Promise.reject(new Error('timeout')))
    vi.advanceTimersByTime(5 * 60_000)
    await flushPromises()

    expect(w.text()).toContain('받아 둔 결론')
    expect(w.text()).not.toContain('결론을 불러오지 못했습니다')
  })
})
