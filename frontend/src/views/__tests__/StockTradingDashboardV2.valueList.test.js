import { describe, it, expect, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import Comp from '../StockTradingDashboardV2.vue'
import { VALUE_LIST_BASIS, VALUE_LIST_RULES, valueNetLine } from '../../utils/marketDataLabels'
import { todayKstIso } from '../../utils/stockFormat'

vi.mock('../../utils/api', async (orig) => {
  const real = await orig()
  return {
    ...real,
    recommendationAPI: { ...real.recommendationAPI, getValueTop10: vi.fn() },
    watchlistAPI: { ...real.watchlistAPI, getList: vi.fn().mockResolvedValue({ data: { data: [] } }) }
  }
})
import { recommendationAPI } from '../../utils/api'

/**
 * 💎저평가 목록을 발굴 탭에 다시 보인다(2026-10-07).
 *
 * <p>재현: 사용자 "주식 가치에 비해 저가인 종목도 볼 수 있는 거지?" — 7/1 발굴 축소로 목록 5트랙이 전부 숨어 있어 저평가 목록은
 * 화면 어디에서도 열 수 없었다(종합판단 '발굴 트랙 포함' 토글에 섞여 나올 뿐). 그날 백엔드에서 그 목록의 입력(부채비율)·순위
 * (이익의 질·동점 순서)를 고쳤다. 나머지 4트랙은 그대로 숨긴다.
 */
describe('발굴 탭 💎저평가 목록', () => {
  const data = Comp.data.call(Object.assign({ $route: { query: {} } }, Comp.methods))

  it('목록 줄이 보이고, 보이는 트랙은 💎저평가·👑주도주 둘이다(2026-11-19) — 나머지 4트랙은 그대로 숨김', () => {
    expect(data.discoverListVisible).toBe(true)
    const shown = Comp.computed.shownDiscoverListTabs.call(data)
    expect(shown.map(t => t.key)).toEqual(['value', 'leaders'])
    expect(shown[0].label).toContain('저평가')
    expect(shown[1].label).toContain('주도주')
  })

  it('발굴 첫 화면은 목록(2026-11-19) — 심화 화면 딥링크(?sub=board·backtest·…)만 종합판단 쪽(deep)으로', () => {
    const group = (query) => Comp.methods.resolveInitialDiscoverGroup.call({ $route: { query } })
    expect(group({})).toBe('list')
    expect(group({ sub: 'value' })).toBe('list')
    expect(group({ sub: 'leaders' })).toBe('list')
    expect(group({ sub: 'zzz' })).toBe('list')
    for (const sub of ['board', 'backtest', 'total', 'ai-strategy', 'screener', 'quant-ta']) {
      expect(group({ sub })).toBe('deep')
    }
    // 첫 화면의 기본 트랙은 저평가, ?sub=leaders 면 주도주
    expect(data.discoverGroup).toBe('list')
    expect(data.discoverListTab).toBe('value')
    expect(Comp.methods.resolveInitialDiscoverList.call({ $route: { query: { sub: 'leaders' } } })).toBe('leaders')
    expect(Comp.methods.resolveInitialDiscoverList.call({ $route: { query: { sub: 'board' } } })).toBe('value')
  })

  it('목록 화면엔 갱신 시각 막대를 띄우지 않는다 — 60초마다 다시 읽지 않는다', () => {
    const show = (group) => Comp.computed.showFreshness.call({ activeGnbTab: 'discover', discoverSubTab: 'board', discoverGroup: group })
    expect(show('list')).toBe(false)
    expect(show('deep')).toBe(true)
  })

  it('서버가 계산 실패(dataAvailable=false)라고 하면 "수집 중"이 아니라 "불러오지 못했습니다"', async () => {
    recommendationAPI.getValueTop10.mockResolvedValueOnce({ data: { success: false, dataAvailable: false, data: [] } })
    const ctx = { valueTopLoading: false, valueTop10: [], valueTopUnavailable: false, valueTopDataTime: '' }
    await Comp.methods.refreshValueTop10.call(ctx)
    expect(ctx.valueTopUnavailable).toBe(true)

    recommendationAPI.getValueTop10.mockResolvedValueOnce({ data: { success: true, dataAvailable: true, data: [{ stockCode: '052790' }], dataTime: '14:10 기준' } })
    await Comp.methods.refreshValueTop10.call(ctx)
    expect(ctx.valueTopUnavailable).toBe(false)
    expect(ctx.valueTop10).toHaveLength(1)

    recommendationAPI.getValueTop10.mockRejectedValueOnce(new Error('network'))
    await Comp.methods.refreshValueTop10.call(ctx)
    expect(ctx.valueTopUnavailable).toBe(false)   // 받아 둔 목록이 있으면 그대로 보인다
    expect(ctx.valueTop10).toHaveLength(1)
  })

  it('재현(12/30): 이미 크게 오른 종목도 제자리인 종목과 같은 모양이었다 — 가격 아래에 20·60거래일 등락', () => {
    const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8').replace(/\r\n/g, '\n')
    const card = src.slice(src.indexOf('id="briefing-section-value"'), src.indexOf('조회 실패를 \'수집 중\'으로 보이지 않는다'))
    expect(card).toMatch(/rec-price-area[\s\S]*v-for="m in valueMoves\(rec\)"[\s\S]*m\.label[\s\S]*:class="m\.sign"[\s\S]*m\.text/)
  })

  it('재현(12/30): 받아 둔 시세가 없는 종목은 카드에 가격이 없었다 — 저장된 주가를 언제 것인지와 함께 보인다', () => {
    const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8').replace(/\r\n/g, '\n')
    const card = src.slice(src.indexOf('id="briefing-section-value"'), src.indexOf('조회 실패를 \'수집 중\'으로 보이지 않는다'))
    expect(card).toMatch(/v-for="p in \[valueCardPrice\(rec\)\]"[\s\S]*p\.price[\s\S]*p\.basis/)
    const price = (rec, valueQuotes = {}) => Comp.methods.valueCardPrice.call({ valueQuotes }, rec)
    expect(price({ stockCode: 'A', valuePrice: 11000, valuePriceBasis: '12/29 종가' })).toEqual({ price: 11000, change: null, basis: '12/29 종가' })
    expect(price({ stockCode: 'A', currentPrice: 11200, changeRate: 1.8, valuePrice: 11000 })).toEqual({ price: 11200, change: 1.8, basis: null })
    expect(price({ stockCode: 'A' })).toEqual({ price: null, change: null, basis: null })
  })

  it('재현(12/30): 장중에 열어도 어제 종가만 보였다 — 장이 열린 동안엔 카드에 지금 시세와 그 시각', () => {
    const at = todayKstIso() + 'T13:42:10'
    const shown = Comp.methods.valueCardPrice.call({ valueQuotes: { A: { price: 11300, change: 2.73, at } } },
      { stockCode: 'A', valuePrice: 11000, valuePriceBasis: '12/29 종가' })
    expect(shown).toMatchObject({ price: 11300, change: 2.73, basis: '13:42' })

    // 보고 있는 목록만, 장이 열린 동안만
    const live = (over) => Comp.computed.livePriceList.call({ activeGnbTab: 'discover', discoverGroup: 'list', discoverListTab: 'value', currentPhaseKey: 'during', ...over })
    expect([live({}), live({ discoverListTab: 'leaders' })]).toEqual(['value', 'leaders'])
    for (const off of [{ currentPhaseKey: 'post' }, { currentPhaseKey: 'pre' }, { activeGnbTab: 'today' }, { discoverGroup: 'deep' }, { discoverListTab: 'growth' }]) {
      expect(live(off)).toBe(null)
    }

    const read = vi.fn(), readPrices = vi.fn()
    const ctx = (livePriceList) => ({ livePriceList, valueTop10: [{ stockCode: 'A' }, { stockCode: 'B' }], _valueQuoteReader: { read }, $refs: { leaders: { readPrices } } })
    Comp.methods.refreshListPrices.call(ctx(null))
    expect([read.mock.calls.length, readPrices.mock.calls.length]).toEqual([0, 0])
    Comp.methods.refreshListPrices.call(ctx('value'))
    expect(read.mock.calls).toEqual([[['A', 'B']]])
    Comp.methods.refreshListPrices.call(ctx('leaders'))
    expect(readPrices).toHaveBeenCalledOnce()
    expect(Comp.computed.phaseBanner.call({ currentPhaseKey: 'during', showFreshness: false, livePriceList: 'value' }).hint).toContain('주가만 5분마다')
  })

  it('재현(11/10): 상위가 전부 만점이라 순서는 PER → PBR 인데 카드엔 그 값이 없었다 — 카드가 PER·PBR 을 보인다', () => {
    const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')
    expect(src).toContain('{{ valueMultiplesLine(rec, valueDividend) }}')
    expect(Comp.methods.valueMultiplesLine({ valuePer: 1.3, valuePbr: 0.18 })).toBe('PER 1.3배 · PBR 0.18배')
    // 하나만 모르면 '-', 둘 다 모르면 줄을 만들지 않는다(0 은 결측 — §4c)
    expect(Comp.methods.valueMultiplesLine({ valuePer: null, valuePbr: 0.5 })).toBe('PER - · PBR 0.50배')
    expect(Comp.methods.valueMultiplesLine({ valuePer: 0, valuePbr: null })).toBeNull()
    expect(Comp.methods.valueMultiplesLine({})).toBeNull()
  })

  it('목록이 무엇을 재는지·성과 검증 전이라는 문구를 보인다', () => {
    const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')
    expect(src).toContain('{{ VALUE_LIST_BASIS }}')
    expect(VALUE_LIST_BASIS).toContain('검증 전')
    expect(VALUE_LIST_RULES).toContain('PER 낮은 순')
    expect(VALUE_LIST_RULES).toContain('일회성 이익')
    expect(src).toContain('저평가 목록을 불러오지 못했습니다')
  })
})

/**
 * 발굴 탭 갱신 표시가 그 화면과 맞는다(2026-10-19, 리뷰 에이전트 지적).
 * 재현: ① 💎저평가 목록·백테스트는 60초마다 다시 읽지 않는데(갱신 막대도 숨김) 국면 띠는 "실시간 추적 중 · 60초 자동 갱신"이었다.
 * ② 💎저평가에서 🧭종합판단으로 돌아오면 서브탭이 그대로 'board' 라 시각을 지우는 감시가 안 돌아, 새 보드가 읽는 동안·실패해도
 * 예전 보드의 '20분 전'이 남았다.
 */
describe('발굴 탭 갱신 표시', () => {
  it('재현: 60초마다 다시 읽지 않는 화면이면 국면 띠가 "60초 자동 갱신"이라 하지 않는다', () => {
    const banner = Comp.computed.phaseBanner.call({ currentPhaseKey: 'during', showFreshness: false })
    expect(banner.hint).not.toContain('60초 자동 갱신')
    expect(banner.label).toBe('장 진행 중')
  })

  it('다시 읽는 화면(시장·종합판단)이면 종전대로', () => {
    expect(Comp.computed.phaseBanner.call({ currentPhaseKey: 'during', showFreshness: true }).hint).toContain('60초 자동 갱신')
  })

  it('재현: 목록 ↔ 심화를 오가면 이전 화면의 갱신 시각을 지운다', () => {
    const ctx = { lastUpdated: new Date(2026, 9, 19, 10, 0) }
    Comp.watch.discoverGroup.call(ctx, 'deep', 'list')
    expect(ctx.lastUpdated).toBeNull()
  })
})

/**
 * 💎저평가 시가총액 크기 선택(2026-11-19, 사용자 "원하는 건 저평가 종목·국내 주도주").
 * 재현(11/18 운영 자료): 만점 조건을 채우는 약 165종목 중 146개가 시가총액 3천억 원 미만이고 동점은 PER 낮은 순이라 상위 10 이 전부
 * 작은 회사였다 — 큰 회사 가운데 싼 종목을 볼 길이 없었다. 크기를 고르면 점수·순서는 그대로 두고 대상만 줄인다.
 */
describe('💎저평가 시가총액 크기 선택', () => {
  const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')
  const newCtx = (over = {}) => ({
    valueTopLoading: false, valueTop10: [], valueTopUnavailable: false, valueTopDataTime: '', valueMinCapEok: 0,
    valueTradableOnly: false, valueTraded: { floor: null, basisDate: null, depth: null },
    refreshValueTop10: Comp.methods.refreshValueTop10, reloadValueList: Comp.methods.reloadValueList, ...over
  })

  it('선택지는 전체 · 3천억 이상 · 1조 이상 — 기본은 전체', () => {
    const data = Comp.data.call(Object.assign({ $route: { query: {} } }, Comp.methods))
    expect(data.VALUE_SIZE_CHOICES.map(c => c.minCapEok)).toEqual([0, 3000, 10000])
    expect(data.valueMinCapEok).toBe(0)
    expect(src).toContain('v-for="c in VALUE_SIZE_CHOICES"')
    expect(src).toContain('@click="selectValueSize(c.minCapEok)"')
  })

  it('크기를 고르면 그 하한으로 다시 읽고, 다른 크기의 목록을 먼저 비운다', async () => {
    recommendationAPI.getValueTop10.mockReset()
    recommendationAPI.getValueTop10.mockResolvedValueOnce({ data: { dataAvailable: true, data: [{ stockCode: '005930' }], dataTime: '11/19 10:00 기준' } })
    const ctx = newCtx({ valueTop10: [{ stockCode: '900001' }], valueTopDataTime: '옛 시각' })

    Comp.methods.selectValueSize.call(ctx, 10000)
    expect(ctx.valueMinCapEok).toBe(10000)
    expect(ctx.valueTop10).toEqual([])               // 작은 회사 목록을 '1조 이상'이라며 보이지 않는다
    expect(ctx.valueTopDataTime).toBe('')
    expect(recommendationAPI.getValueTop10).toHaveBeenCalledWith(10000, false)
    await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
    expect(ctx.valueTop10).toEqual([{ stockCode: '005930' }])
    expect(ctx.valueTopLoading).toBe(false)
  })

  it('같은 크기를 다시 누르면 다시 읽지 않는다 — 선택지 밖의 값은 전체로 본다', () => {
    recommendationAPI.getValueTop10.mockReset()
    const ctx = newCtx({ valueMinCapEok: 3000 })
    Comp.methods.selectValueSize.call(ctx, 3000)
    expect(recommendationAPI.getValueTop10).not.toHaveBeenCalled()

    recommendationAPI.getValueTop10.mockResolvedValue({ data: { dataAvailable: true, data: [] } })
    Comp.methods.selectValueSize.call(ctx, 5000)      // 선택지에 없다 → 전체(0)
    expect(ctx.valueMinCapEok).toBe(0)
    expect(recommendationAPI.getValueTop10).toHaveBeenCalledWith(0, false)
  })

  it('재현 방지: 크기를 빠르게 바꾸면 늦게 온 이전 크기의 응답은 버린다', async () => {
    recommendationAPI.getValueTop10.mockReset()
    let resolveSmall
    recommendationAPI.getValueTop10
      .mockReturnValueOnce(new Promise((r) => { resolveSmall = r }))                                   // 3천억 이상 — 늦게 온다
      .mockResolvedValueOnce({ data: { dataAvailable: true, data: [{ stockCode: 'LARGE' }] } })         // 1조 이상
    const ctx = newCtx()

    Comp.methods.selectValueSize.call(ctx, 3000)
    Comp.methods.selectValueSize.call(ctx, 10000)
    await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
    expect(ctx.valueTop10).toEqual([{ stockCode: 'LARGE' }])

    resolveSmall({ data: { dataAvailable: true, data: [{ stockCode: 'MID' }] } })
    await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
    expect(ctx.valueTop10).toEqual([{ stockCode: 'LARGE' }])    // 3천억 목록이 1조 화면을 덮지 않는다
    expect(ctx.valueTopLoading).toBe(false)
  })

  it('고른 크기는 이 브라우저에 기억한다 — 저장값이 선택지에 없으면 전체', () => {
    recommendationAPI.getValueTop10.mockReset()
    recommendationAPI.getValueTop10.mockResolvedValue({ data: { dataAvailable: true, data: [] } })
    localStorage.removeItem('discover.valueMinCapEok')
    expect(Comp.methods.resolveInitialValueSize.call({})).toBe(0)

    Comp.methods.selectValueSize.call(newCtx(), 3000)
    expect(localStorage.getItem('discover.valueMinCapEok')).toBe('3000')
    expect(Comp.methods.resolveInitialValueSize.call({})).toBe(3000)

    localStorage.setItem('discover.valueMinCapEok', '777')
    expect(Comp.methods.resolveInitialValueSize.call({})).toBe(0)
    localStorage.removeItem('discover.valueMinCapEok')
  })

  it('크기를 고른 목록이 비면 "수집 중"이 아니라 그 크기에 종목이 없다고 말한다', () => {
    expect(src).toContain('이 크기에서 점수를 받은 종목이 없습니다')
    expect(src.indexOf('v-else-if="valueMinCapEok > 0"')).toBeLessThan(src.indexOf('저평가 종목 데이터 수집 중'))
  })

  it('카드에 시가총액을 보인다 — 작은 회사인지 큰 회사인지', () => {
    expect(Comp.methods.valueMultiplesLine({ valuePer: 6, valuePbr: 0.65, valueMarketCapEok: 150000 })).toBe('PER 6.0배 · PBR 0.65배 · 시총 15.0조')
    expect(Comp.methods.valueMultiplesLine({ valuePer: 0.5, valuePbr: 0.2, valueMarketCapEok: 682 })).toBe('PER 0.5배 · PBR 0.20배 · 시총 682억')
    expect(Comp.methods.valueMultiplesLine({ valuePer: 0.5, valuePbr: 0.2, valueMarketCapEok: null })).toBe('PER 0.5배 · PBR 0.20배')
  })
})

/**
 * 💎저평가 — 하루에 얼마나 거래되는지(2026-12-28).
 * 재현(12/24 운영 순위): 전체 목록 상위 10 이 전부 20거래일 평균 거래대금 5억 원 미만이었다(대산F&B 하루 3,300만원) — 화면 가격으로 사고팔기
 * 어려운 종목인데 카드는 그 말을 하지 않았고, 거래되는 종목만 볼 길도 없었다(상위 150 중 19종목, 첫 종목이 16위).
 */
describe('💎저평가 하루 거래대금 · 거래되는 종목만', () => {
  const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')
  const traded = { floor: 5, basisDate: '2026-12-24', depth: 125 }
  const newCtx = (over = {}) => ({
    valueTopLoading: false, valueTop10: [], valueTopUnavailable: false, valueTopDataTime: '', valueMinCapEok: 0,
    valueTradableOnly: false, valueTraded: { floor: null, basisDate: null, depth: null },
    refreshValueTop10: Comp.methods.refreshValueTop10, reloadValueList: Comp.methods.reloadValueList, ...over
  })
  const settle = async () => { for (let i = 0; i < 4; i++) await Promise.resolve() }

  it('카드에 하루 거래대금을 적고, 하한(5억)이 안 되면 거래 적음이라고 경고한다', () => {
    expect(src).toContain('valueTradedLine(rec, valueTraded)')
    const line = (v) => Comp.methods.valueTradedLine({ avgTradedValueEok: v }, traded)
    expect(line(0.33)).toEqual({ text: '하루 거래 3,300만원 · 거래 적음', thin: true })
    expect(line(4.96)).toEqual({ text: '하루 거래 4.96억 · 거래 적음', thin: true })
    expect(line(5)).toEqual({ text: '하루 거래 5억', thin: false })
    expect(line(908.92)).toEqual({ text: '하루 거래 909억', thin: false })
  })

  it('모르는 종목은 모른다고, 아직 재지 않았으면 줄을 만들지 않는다 — 0 으로 보이지 않는다', () => {
    expect(Comp.methods.valueTradedLine({ avgTradedValueEok: null }, traded)).toEqual({ text: '하루 거래 확인 불가', thin: false })
    expect(Comp.methods.valueTradedLine({ avgTradedValueEok: null }, { floor: 5, basisDate: null, depth: null })).toBeNull()
  })

  it("'거래되는 종목만'을 누르면 서버에 그 보기로 다시 묻고 이 브라우저에 기억한다", async () => {
    recommendationAPI.getValueTop10.mockReset()
    recommendationAPI.getValueTop10.mockResolvedValue({ data: {
      dataAvailable: true, data: [{ stockCode: '005710', avgTradedValueEok: 5.35 }], dataTime: '12/28 09:10 기준',
      minAvgTradedValueEok: 5, tradedBasisDate: '2026-12-24', tradedDepth: 125 } })
    localStorage.removeItem('discover.valueTradableOnly')
    expect(Comp.methods.resolveInitialValueTradable.call({})).toBe(false)      // 기본은 종전 목록 그대로
    const ctx = newCtx({ valueTop10: [{ stockCode: '900001' }], valueTopDataTime: '옛 시각', valueMinCapEok: 3000 })

    Comp.methods.toggleValueTradable.call(ctx)
    expect(ctx.valueTradableOnly).toBe(true)
    expect(ctx.valueTop10).toEqual([])                                         // 거래 안 되는 종목을 '거래되는 종목'이라며 보이지 않는다
    expect(recommendationAPI.getValueTop10).toHaveBeenCalledWith(3000, true)
    await settle()
    expect(ctx.valueTop10).toHaveLength(1)
    expect(ctx.valueTraded).toEqual(traded)
    expect(localStorage.getItem('discover.valueTradableOnly')).toBe('1')
    expect(Comp.methods.resolveInitialValueTradable.call({})).toBe(true)

    Comp.methods.toggleValueTradable.call(ctx)                                 // 다시 누르면 전체로
    expect(recommendationAPI.getValueTop10).toHaveBeenLastCalledWith(3000, false)
    expect(localStorage.getItem('discover.valueTradableOnly')).toBe('0')
    localStorage.removeItem('discover.valueTradableOnly')
  })

  it('재현 방지: 단추를 빠르게 두 번 누르면 늦게 온 이전 보기의 응답은 버린다', async () => {
    recommendationAPI.getValueTop10.mockReset()
    let resolveTradable
    recommendationAPI.getValueTop10
      .mockReturnValueOnce(new Promise((r) => { resolveTradable = r }))
      .mockResolvedValueOnce({ data: { dataAvailable: true, data: [{ stockCode: 'FULL' }] } })
    const ctx = newCtx()
    Comp.methods.toggleValueTradable.call(ctx)
    Comp.methods.toggleValueTradable.call(ctx)
    await settle()
    resolveTradable({ data: { dataAvailable: true, data: [{ stockCode: 'TRADED' }] } })
    await settle()
    expect(ctx.valueTop10).toEqual([{ stockCode: 'FULL' }])
    localStorage.removeItem('discover.valueTradableOnly')
  })

  it('목록 위엔 5억이 안 되는 종목이 몇인지만 말하고, 정의와 규칙은 목록 아래에 적는다(폰 첫 화면에 종목이 보이게)', () => {
    const base = { valueTradableOnly: false, valueTraded: traded, valueTop10: [] }
    const note = (over) => Comp.computed.valueTradedNote.call({ ...base, ...over })
    const foot = (over) => Comp.computed.valueListFoot.call({ ...base, ...over })
    const items = [{ avgTradedValueEok: 0.33 }, { avgTradedValueEok: 1.47 }, { avgTradedValueEok: 8.03 }, { avgTradedValueEok: null }]
    expect(note({ valueTop10: items })).toBe('4종목 중 2종목은 하루 거래가 5억 원이 안 돼 화면 가격으로 사고팔기 어려울 수 있습니다')
    expect(note({ valueTop10: [{ avgTradedValueEok: 9 }] })).toBeNull()
    expect(note({ valueTradableOnly: true, valueTop10: items })).toBeNull()
    expect(note({ valueTop10: items, valueTraded: { floor: 5, basisDate: null, depth: null } })).toBeNull()

    expect(foot()).toBe(`${VALUE_LIST_RULES} · 하루 거래는 20거래일 평균 거래대금(KRX, 12/24까지)`)
    expect(foot({ valueTradableOnly: true })).toContain('5억 원 이상인 종목만 보는 중(순위 125위까지 확인) — 점수와 순서는 그대로입니다')
    expect(foot({ valueTraded: { floor: 5, basisDate: null, depth: null } })).toBe(VALUE_LIST_RULES)   // 아직 재지 않았으면 정의를 말하지 않는다
    expect(src.indexOf('{{ valueTradedNote }}')).toBeLessThan(src.indexOf('v-else-if="valueTop10.length" class="rec-list"'))
    expect(src.indexOf('{{ valueListFoot }}')).toBeGreaterThan(src.indexOf('v-else-if="valueTop10.length" class="rec-list"'))
  })

  it("재현 방지: '거래 적음' 경고색이 카드 글자색(.rec-multiples)에 덮이지 않는다", () => {
    const css = src.slice(src.indexOf('<style scoped>'))
    expect(css).toContain('.rec-multiples.rec-traded-thin {')
  })

  it('서버가 하한을 껐으면(null) 단추를 감춘다 — 고를 기준이 없다', () => {
    const show = (over) => Comp.computed.showValueTradable.call({ valueTradableOnly: false, valueTraded: traded, ...over })
    expect(show({})).toBe(true)
    expect(show({ valueTraded: { floor: null, basisDate: '2026-12-24', depth: 20 } })).toBe(false)
    expect(show({ valueTraded: { floor: null, basisDate: null, depth: null } })).toBe(true)      // 아직 응답 전 — 단추 자리가 흔들리지 않게 보인다
  })

  it("빈 목록의 이유를 가른다 — 아직 못 쟀다 / 그런 종목이 없다", () => {
    const empty = (over) => Comp.computed.valueTradableEmpty.call({ valueTradableOnly: true, valueTraded: traded, ...over })
    expect(empty({})).toBe('하루 5억 원 이상 거래되는 종목이 없습니다')
    expect(empty({ valueTraded: { floor: 5, basisDate: null, depth: null } })).toBe('하루 거래대금을 아직 재지 못했습니다')
    expect(empty({ valueTradableOnly: false })).toBeNull()
    expect(src.indexOf('v-else-if="valueTradableEmpty"')).toBeGreaterThan(src.indexOf('v-else-if="valueTopUnavailable"'))
    expect(src.indexOf('v-else-if="valueTradableEmpty"')).toBeLessThan(src.indexOf('v-else-if="valueMinCapEok > 0"'))
  })
})

/** 👑주도주 목록은 발굴 탭 목록 줄에서 연다(2026-11-19) — 스스로 읽는 컴포넌트라 허브가 따로 부르지 않는다. */
/** 💎저평가 — '이 목록대로 샀다면'(2026-12-28). 보기(크기)마다 따로 잰 성적이라, 보기를 바꾸면 이전 보기의 성적부터 지운다. */
describe('💎저평가 카드의 배당수익률(2026-12-28)', () => {
  const DIVIDEND = { basisDate: '2026-12-24', yieldPct: { '003800': 7.33, '000270': 6.1 } }

  it('재현: 싸게 사서 오래 갖는 목록인데 카드가 배당을 말하지 않았다 — PER·PBR 옆에 적는다', () => {
    expect(Comp.methods.valueMultiplesLine({ stockCode: '003800', valuePer: 6.7, valuePbr: 0.45, valueMarketCapEok: 3482 }, DIVIDEND))
      .toBe('PER 6.7배 · PBR 0.45배 · 배당 7.3% · 시총 3,482억')
    expect(Comp.methods.valueMultiplesLine({ stockCode: '003800', valuePer: null, valuePbr: null, valueMarketCapEok: 3482 }, DIVIDEND))
      .toBe('배당 7.3% · 시총 3,482억')
    const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')
    expect(src).toContain('{{ valueMultiplesLine(rec, valueDividend) }}')
  })

  it('배당이 없거나 모르는 종목·받지 못한 날은 말하지 않는다 — 0% 로 보이지 않는다', () => {
    const rec = { stockCode: '225590', valuePer: 1.6, valuePbr: 0.19 }
    for (const dividend of [DIVIDEND, { basisDate: '2026-12-24', yieldPct: { 225590: 0 } }, { basisDate: '2026-12-24', yieldPct: { 225590: null } }, null, undefined, {}]) {
      expect(Comp.methods.valueMultiplesLine(rec, dividend)).toBe('PER 1.6배 · PBR 0.19배')
    }
  })

  it('목록 아래에 무엇을 무엇으로 나눈 값인지 적는다 — 보이는 배당이 없으면 적지 않는다', () => {
    const foot = (valueDividend) => Comp.computed.valueListFoot.call(
      { valueTraded: { floor: 5, basisDate: '2026-12-24', depth: null }, valueTradableOnly: false, valueNetBuy: null, valueDividend })
    expect(foot(DIVIDEND)).toContain('배당은 최근 1년 배당 ÷ 12/24 종가(네이버 증권)')
    expect(foot({ basisDate: '2026-12-24', yieldPct: {} })).not.toContain('배당은')
    // 네이버만 막혀 배당 일정만 아는 날 — 배당수익률 설명은 없고 배당락 설명은 남는다
    const onlySchedule = foot({ basisDate: null, yieldPct: {}, upcoming: { '003800': { recordDate: '2027-02-26', buyBy: '2027-02-24', cashPerShare: 1200 } } })
    expect(onlySchedule).not.toContain('배당은')
    expect(onlySchedule).toContain('(배당락)')
    expect(foot(null)).not.toContain('배당은')
  })

  it('다음 배당은 언제까지 사야 받는지까지 — 금액이 정해지고 아직 살 수 있는 것만(2026-12-29)', () => {
    const next = { recordDate: '2027-02-26', buyBy: '2027-02-24', cashPerShare: 1200, payDate: null }
    expect(Comp.methods.dividendDeadlineLine(next)).toBe('배당 1주 1,200원 — 2/24까지 산 사람이 받습니다(기준일 2/26)')
    for (const unknown of [null, undefined, {}, { ...next, cashPerShare: 0 }, { ...next, cashPerShare: null }, { ...next, buyBy: null }]) {
      expect(Comp.methods.dividendDeadlineLine(unknown)).toBeNull()
    }
    const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')
    expect(src).toContain('v-if="dividendDeadlineLine(valueDividend?.upcoming?.[rec.stockCode])"')
    // 배당만 보고 사지 않게 — 카드에 그 줄이 있을 때만 목록 아래에 한마디
    const foot = (valueDividend) => Comp.computed.valueListFoot.call(
      { valueTraded: { floor: 5, basisDate: '2026-12-24', depth: null }, valueTradableOnly: false, valueNetBuy: null, valueDividend })
    expect(foot({ ...DIVIDEND, upcoming: { '003800': next } })).toContain('다음 거래일엔 주가가 배당만큼 낮게 시작합니다(배당락)')
    expect(foot({ ...DIVIDEND, upcoming: {} })).not.toContain('배당락')
    expect(foot(DIVIDEND)).not.toContain('배당락')
  })

  it('응답의 배당을 담고, 보기를 바꾸면 새 응답이 올 때까지 비운다', async () => {
    recommendationAPI.getValueTop10.mockResolvedValueOnce({ data: { dataAvailable: true, data: [{ stockCode: '003800' }], dividend: DIVIDEND } })
    const ctx = { valueTopLoading: false, valueTop10: [], valueDividend: null }
    await Comp.methods.refreshValueTop10.call(ctx)
    expect(ctx.valueDividend).toEqual(DIVIDEND)

    ctx.refreshValueTop10 = vi.fn()
    Comp.methods.reloadValueList.call(ctx)
    expect(ctx.valueDividend).toBeNull()
  })
})

describe('💎저평가 카드의 최근 분기 이익', () => {
  const QUARTER = { available: true, byCode: { '011780': { periodEnd: '2026-09-30', operatingProfitEok: -208.28, yearAgoOperatingProfitEok: 844.34 } } }

  it('카드에 그 줄이 있고, 목록 아래에 무엇과 견준 값인지 적는다', () => {
    const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')
    expect(src).toContain('<QuarterResultLine class="rec-multiples" :stock-code="rec.stockCode" :quarters="valueQuarter" />')
    const foot = (valueQuarter) => Comp.computed.valueListFoot.call(
      { valueTraded: { floor: 5, basisDate: '2026-12-24', depth: null }, valueTradableOnly: false, valueNetBuy: null, valueDividend: null, valueQuarter })
    expect(foot(QUARTER)).toContain('분기 이익은 최근 분기를 1년 전 같은 분기와 견준 값(공시)')
    expect(foot(null)).not.toContain('분기 이익은')
  })

  it('응답의 분기 이익을 담고, 보기를 바꾸면 새 응답이 올 때까지 비운다', async () => {
    recommendationAPI.getValueTop10.mockResolvedValueOnce({ data: { dataAvailable: true, data: [{ stockCode: '011780' }], quarter: QUARTER } })
    const ctx = { valueTopLoading: false, valueTop10: [], valueQuarter: null }
    await Comp.methods.refreshValueTop10.call(ctx)
    expect(ctx.valueQuarter).toEqual(QUARTER)

    ctx.refreshValueTop10 = vi.fn()
    Comp.methods.reloadValueList.call(ctx)
    expect(ctx.valueQuarter).toBeNull()
  })
})

describe('💎저평가 카드의 외국인+기관 순매수', () => {
  const NET = { available: true, windowDays: 20, from: '2026-11-27', through: '2026-12-24',
    byCode: { 105630: { sumEok: 0.33, days: 20 }, 225590: { sumEok: -12.4, days: 11 }, '000660': { sumEok: 0, days: 20 } } }

  it('작은 회사의 순매수도 읽히는 단위로 — 스무 날을 못 채웠으면 며칠치인지, 색은 부호를 따른다', () => {
    expect(valueNetLine({ stockCode: '105630' }, NET)).toEqual({ label: '외국인+기관 20일', amount: '+3,300만원', sign: 'positive' })
    expect(valueNetLine({ stockCode: '225590' }, NET)).toEqual({ label: '외국인+기관 20일', amount: '-12.4억 (11일치)', sign: 'negative' })
    expect(valueNetLine({ stockCode: '000660' }, NET)).toEqual({ label: '외국인+기관 20일', amount: '0원', sign: '' })
  })

  it('표에 없는 종목·조회 실패·옛 응답은 줄을 만들지 않는다 — 0 으로 보이지 않는다', () => {
    expect(valueNetLine({ stockCode: '005930' }, NET)).toBeNull()
    expect(valueNetLine({ stockCode: '105630' }, { available: false, windowDays: 20, byCode: {} })).toBeNull()
    expect(valueNetLine({ stockCode: '105630' }, null)).toBeNull()
  })

  it('목록 아래에 언제까지 더한 값인지 적고, 못 읽었으면 그렇게 말한다', () => {
    const foot = (valueNetBuy, basisDate = '2026-12-24') => Comp.computed.valueListFoot.call(
      { valueTraded: { floor: 5, basisDate, depth: null }, valueTradableOnly: false, valueNetBuy })
    expect(foot(NET)).toContain('외국인+기관은 20거래일 순매수 합(장 마감 확정치, 12/24까지)')
    expect(foot(NET, null)).toContain('12/24까지')
    expect(foot({ available: false })).toContain('외국인+기관 순매수는 조회하지 못했습니다')
    expect(foot({ available: true, through: null, byCode: {} })).not.toContain('외국인')
    expect(foot(null)).not.toContain('외국인')
  })

  it('응답의 순매수를 담고, 보기를 바꾸면 새 응답이 올 때까지 비운다', async () => {
    recommendationAPI.getValueTop10.mockResolvedValueOnce({ data: { dataAvailable: true, data: [{ stockCode: '105630' }], netBuy: NET } })
    const ctx = { valueTopLoading: false, valueTop10: [], valueNetBuy: null }
    await Comp.methods.refreshValueTop10.call(ctx)
    expect(ctx.valueNetBuy).toEqual(NET)

    ctx.refreshValueTop10 = vi.fn()
    Comp.methods.reloadValueList.call(ctx)
    expect(ctx.valueNetBuy).toBeNull()
  })
})

describe('💎저평가 이 목록대로 샀다면', () => {
  const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')
  const report = { through: '2026-12-24', horizons: [{ holdingDays: 20, startDays: 26, aheadDays: 15, separateTests: 2, listPct: 0.28, peerPct: -0.58,
    kospiPct: -4.97, firstDay: '2026-10-13', lastDay: '2026-11-25', firstResultDay: '2026-11-11' }] }
  const thin = { through: '2026-12-24', horizons: [{ ...report.horizons[0], listPct: -2.93, aheadDays: 6 }] }

  it('응답의 성적을 담고, 보기를 바꾸면 새 응답이 올 때까지 비운다', async () => {
    recommendationAPI.getValueTop10.mockReset()
    recommendationAPI.getValueTop10.mockResolvedValue({ data: { dataAvailable: true, data: [], dataTime: '', performance: report, tradablePerformance: thin } })
    const ctx = { valueTopLoading: false, valueTop10: [], valueTopUnavailable: false, valueTopDataTime: '', valueMinCapEok: 3000, valueTradableOnly: false,
      valueTraded: { floor: null, basisDate: null, depth: null }, valuePerformance: { through: '옛 보기' }, valueTradablePerformance: { through: '옛 보기' },
      refreshValueTop10: Comp.methods.refreshValueTop10 }
    Comp.methods.reloadValueList.call(ctx)
    expect(ctx.valuePerformance).toBeNull()
    expect(ctx.valueTradablePerformance).toBeNull()
    for (let i = 0; i < 4; i++) await Promise.resolve()
    expect(ctx.valuePerformance).toEqual(report)
    expect(ctx.valueTradablePerformance).toEqual(thin)
  })

  it('견준 전체의 이름은 고른 크기를 따르고, 재지 않은 보기(거래되는 종목만)는 재지 않았다고 말한다', () => {
    const peer = (valueMinCapEok) => Comp.computed.valuePeerLabel.call({ valueMinCapEok })
    expect([peer(0), peer(3000), peer(10000)]).toEqual(['전 종목', '3천억 원 이상 전체', '1조 원 이상 전체'])
    const unmeasured = (over) => Comp.computed.valuePerformanceUnmeasured.call({ valueTradableOnly: true, valueTop10: [{}], ...over })
    expect(unmeasured()).toContain('아직 재지 못했습니다')
    expect(unmeasured({ valueTradableOnly: false })).toBe('')
    expect(unmeasured({ valueTop10: [] })).toBe('')              // 목록이 비었으면 성적 얘기도 하지 않는다
    expect(src).toContain('<ListPerformanceLine :performance="valuePerformance"')
    expect(src).toContain(':alternative="valuePerformanceAlternative"')
  })
})

describe('💎저평가 — 거래되는 종목만 골랐다면', () => {
  const alternative = (over) => Comp.computed.valuePerformanceAlternative.call({ valueTraded: { floor: 5 }, valueTradablePerformance: { horizons: [] }, ...over })

  it('하한과 함께 말하고, 하한이 꺼졌거나 아직 재지 못했으면 만들지 않는다', () => {
    expect(alternative().label).toBe('하루 5억 원 이상 거래되는 종목만 골랐다면')
    expect(alternative({ valueTraded: { floor: null } })).toBeNull()
    expect(alternative({ valueTradablePerformance: null })).toBeNull()
  })
})

describe('발굴 탭 👑주도주 목록', () => {
  const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')

  it('목록 줄에서 주도주를 고르면 그 화면만 그린다 — 누른 종목은 상세로', () => {
    expect(src).toContain(`<SectionLeaders v-if="activeGnbTab === 'discover' && discoverGroup === 'list' && discoverListTab === 'leaders'"`)
    expect(src).toContain('@open-stock="goToStock"')
    const ctx = { discoverGroup: 'deep', discoverListTab: 'value', ensureDiscoverListLoaded: vi.fn() }
    Comp.methods.selectDiscoverList.call(ctx, 'leaders')
    expect(ctx.discoverGroup).toBe('list')
    expect(ctx.discoverListTab).toBe('leaders')
  })

  it('주도주를 골라도 다른 목록 API 를 부르지 않는다(보는 목록만 읽는다)', () => {
    const ctx = {
      valueTop10: [], growthTop10: [], oversoldTop10: [], earningsTop10: [], smartMoneyTop10: [],
      refreshValueTop10: vi.fn(), refreshGrowthTop10: vi.fn(), refreshOversoldTop10: vi.fn(),
      refreshEarningsTop10: vi.fn(), refreshSmartMoneyTop10: vi.fn()
    }
    Comp.methods.ensureDiscoverListLoaded.call(ctx, 'leaders')
    for (const fn of [ctx.refreshValueTop10, ctx.refreshGrowthTop10, ctx.refreshOversoldTop10, ctx.refreshEarningsTop10, ctx.refreshSmartMoneyTop10]) {
      expect(fn).not.toHaveBeenCalled()
    }
  })

  it('목록 화면엔 갱신 시각 막대를 띄우지 않는다 — 하루 한 번 바뀌는 목록이다', () => {
    const show = Comp.computed.showFreshness.call({ activeGnbTab: 'discover', discoverSubTab: 'board', discoverGroup: 'list' })
    expect(show).toBe(false)
  })
})

/**
 * 발굴 첫 화면이 목록이 되면서(2026-11-19) 허브를 열 때 도는 요약 로더가 '오늘' 탭에서도 저평가 목록을 미리 읽게 됐다 —
 * 보는 화면만 읽는다(목록 계산은 첫 호출에 수 초 + 공시 검사 30건).
 */
describe('발굴 목록은 발굴 탭을 볼 때만 읽는다', () => {
  const ctxOn = (tab) => ({
    activeGnbTab: tab, discoverGroup: 'list', discoverListTab: 'value', watchlistItems: [], watchlistRisks: {}, phaseLoading: false,
    extractData: (res) => res?.data?.data ?? res?.data ?? res,
    loadChartSignals: vi.fn(), loadStrongSectors: vi.fn(), loadSupplyPanel: vi.fn(), loadPhaseData: vi.fn(),
    ensureDiscoverListLoaded: vi.fn()
  })

  it("재현: '오늘' 탭으로 열면 저평가 목록을 미리 읽지 않는다", async () => {
    const ctx = ctxOn('today')
    await Comp.methods.loadTodaySummary.call(ctx)
    expect(ctx.ensureDiscoverListLoaded).not.toHaveBeenCalled()
    expect(ctx.loadSupplyPanel).toHaveBeenCalled()      // 나머지 요약은 종전대로
  })

  it('발굴 탭으로 바로 열면(?tab=discover) 보고 있는 목록을 읽는다', async () => {
    const ctx = ctxOn('discover')
    await Comp.methods.loadTodaySummary.call(ctx)
    expect(ctx.ensureDiscoverListLoaded).toHaveBeenCalledWith('value')
  })
})

/**
 * 발굴로 가는 링크는 화면 키(?sub=)를 싣고, 허브가 이미 떠 있어도 그 키를 따른다(2026-11-19, 독립 검토 지적).
 *
 * <p>재현: 발굴 첫 화면이 목록이 되자, 화면 키 없이 발굴로 보내던 링크 두 곳 — 09:00 '상승 가속 N종목 포착' 알림과 시장 지도
 * '더 보기' — 이 종합판단 대신 저평가 목록을 열었다(에러 없이). 게다가 둘 다 허브 안에서 눌리는데(알림 종은 머리줄, '더 보기'는 시장 탭)
 * 허브는 sub 를 처음 열 때만 읽어, 링크에 sub 를 실어도 보고 있던 그룹이 그대로였다.
 */
describe('발굴 화면 키(?sub=)', () => {
  const alertSrc = readFileSync(join(process.cwd(), '../backend/src/main/java/com/myplatform/backend/service/RecommendationService.java'), 'utf8')
  const mapSrc = readFileSync(join(process.cwd(), 'src/components/v2/SectionMarketMap.vue'), 'utf8')
  /** 그 주소로 허브를 처음 열면 어느 화면인가 — 허브의 판정 함수 그대로. */
  const opens = (link) => {
    const query = Object.fromEntries(new URLSearchParams(link.split('?')[1] || ''))
    const route = { $route: { query } }
    return {
      tab: Comp.methods.resolveInitialTab.call({ ...route, mapLegacyTab: Comp.methods.mapLegacyTab }),
      group: Comp.methods.resolveInitialDiscoverGroup.call(route),
      sub: Comp.methods.resolveInitialSubTab.call(route)
    }
  }
  /** 허브가 떠 있는 상태 — 감시가 쓰는 메서드만 실제 것으로. */
  const hub = (over = {}) => ({
    activeGnbTab: 'today', discoverGroup: 'list', discoverListTab: 'value', discoverSubTab: 'board',
    selectDiscoverDeep: Comp.methods.selectDiscoverDeep, applyDiscoverSub: Comp.methods.applyDiscoverSub,
    ensureDiscoverListLoaded: vi.fn(), ...over
  })

  it("재현: 09:00 '상승 가속' 알림 링크는 종합판단을 연다", () => {
    const links = [...alertSrc.matchAll(/"(\/stock-dashboard\?[^"]*)"/g)].map(m => m[1])
    expect(links).toHaveLength(1)
    expect(opens(links[0])).toEqual({ tab: 'discover', group: 'deep', sub: 'board' })
  })

  it("재현: 시장 지도 '더 보기' 링크도 종합판단을 연다", () => {
    const link = mapSrc.match(/<router-link to="(\/stock-dashboard[^"]*)"/)?.[1]
    expect(link).toBeTruthy()
    expect(opens(link)).toEqual({ tab: 'discover', group: 'deep', sub: 'board' })
  })

  it('재현: 허브가 떠 있을 때 주소의 sub 가 심화 키로 바뀌면 목록을 보고 있었어도 그 심화 화면으로 간다', () => {
    expect(Comp.watch['$route.query.sub']).toBeTypeOf('function')
    const ctx = hub({ discoverGroup: 'list', discoverSubTab: 'backtest' })
    Comp.watch['$route.query.sub'].call(ctx, 'board')
    expect(ctx.discoverGroup).toBe('deep')
    expect(ctx.discoverSubTab).toBe('board')
    expect(ctx.ensureDiscoverListLoaded).not.toHaveBeenCalled()
  })

  it('sub 가 목록 키(leaders·value)면 그 목록으로 — 발굴 탭을 보고 있을 때만 읽는다', () => {
    const away = hub({ activeGnbTab: 'today', discoverGroup: 'deep' })
    Comp.watch['$route.query.sub'].call(away, 'leaders')
    expect(away.discoverGroup).toBe('list')
    expect(away.discoverListTab).toBe('leaders')
    expect(away.ensureDiscoverListLoaded).not.toHaveBeenCalled()      // 보는 화면만 읽는다 — 탭에 들어갈 때 loadTabData 가 읽는다

    const onDiscover = hub({ activeGnbTab: 'discover', discoverGroup: 'deep', discoverListTab: 'leaders' })
    Comp.watch['$route.query.sub'].call(onDiscover, 'value')
    expect(onDiscover.discoverGroup).toBe('list')
    expect(onDiscover.discoverListTab).toBe('value')
    expect(onDiscover.ensureDiscoverListLoaded).toHaveBeenCalledWith('value')
  })

  it('sub 가 없거나 발굴의 화면 키가 아니면(시장 탭의 news·investor 등) 발굴 화면을 건드리지 않는다', () => {
    for (const sub of [undefined, null, '', 'news', 'investor', 'zzz']) {
      const ctx = hub({ discoverGroup: 'deep', discoverSubTab: 'backtest', discoverListTab: 'leaders' })
      Comp.watch['$route.query.sub'].call(ctx, sub)
      expect([ctx.discoverGroup, ctx.discoverSubTab, ctx.discoverListTab]).toEqual(['deep', 'backtest', 'leaders'])
      expect(ctx.ensureDiscoverListLoaded).not.toHaveBeenCalled()
    }
  })
})

/**
 * 위 감시를 실제 라우터로 돌려 본다(2026-11-19) — 허브 전체를 띄우는 대신 허브의 감시·메서드만 얹은 작은 컴포넌트로.
 * 보는 것: 주소가 바뀌면 감시가 실제로 돌고, 탭 감시(loadTabData 를 부르는 자리)가 돌 때는 발굴 그룹이 이미 정해져 있다.
 */
describe('발굴 화면 키(?sub=) — 실제 라우터에서', () => {
  const mountHub = async (startAt) => {
    const { createRouter, createMemoryHistory } = await import('vue-router')
    const { mount } = await import('@vue/test-utils')
    const seen = []       // 탭 감시가 돌 때의 [탭, 그룹, 목록 트랙, 심화 화면]
    const loaded = []     // 읽은 목록
    const Harness = {
      data: () => ({ activeGnbTab: 'today', discoverGroup: 'list', discoverListTab: 'value', discoverSubTab: 'board' }),
      watch: {
        '$route.query.tab': Comp.watch['$route.query.tab'],
        '$route.query.sub': Comp.watch['$route.query.sub'],
        activeGnbTab(tab) { seen.push([tab, this.discoverGroup, this.discoverListTab, this.discoverSubTab]) }
      },
      methods: {
        mapLegacyTab: Comp.methods.mapLegacyTab,
        applyDiscoverSub: Comp.methods.applyDiscoverSub,
        selectDiscoverDeep: Comp.methods.selectDiscoverDeep,
        ensureDiscoverListLoaded(key) { loaded.push(key) }
      },
      render: () => null
    }
    const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/stock-dashboard', component: Harness }] })
    await router.push(startAt)
    await router.isReady()
    const w = mount(Harness, { global: { plugins: [router] } })
    return { w, router, seen, loaded }
  }

  it("재현: '오늘' 탭에서 알림 링크(?tab=discover&sub=board)를 누르면 종합판단이 열린다 — 목록이 아니라", async () => {
    const { w, router, seen } = await mountHub('/stock-dashboard')
    await router.push('/stock-dashboard?tab=discover&sub=board')
    await w.vm.$nextTick()
    expect([w.vm.activeGnbTab, w.vm.discoverGroup, w.vm.discoverSubTab]).toEqual(['discover', 'deep', 'board'])
    // 탭 감시(목록을 읽을지 정하는 자리)가 돌 때 그룹은 이미 '심화' — 저평가 목록을 헛읽지 않는다
    expect(seen).toEqual([['discover', 'deep', 'value', 'board']])
  })

  it("시장 탭에서 '더 보기'(같은 주소)도, 주도주 딥링크(?sub=leaders)도 따른다", async () => {
    const { w, router, loaded } = await mountHub('/stock-dashboard?tab=market')
    await router.push('/stock-dashboard?tab=discover&sub=board')
    await w.vm.$nextTick()
    expect([w.vm.discoverGroup, w.vm.discoverSubTab]).toEqual(['deep', 'board'])

    await router.push('/stock-dashboard?tab=discover&sub=leaders')
    await w.vm.$nextTick()
    expect([w.vm.activeGnbTab, w.vm.discoverGroup, w.vm.discoverListTab]).toEqual(['discover', 'list', 'leaders'])
    expect(loaded).toEqual(['leaders'])       // 발굴 탭을 보고 있으니 그 목록을 읽게 한다(주도주는 스스로 읽어 실제로는 아무 호출도 없다)

    // 시장 탭의 sub(news)로 가도 발굴 화면은 그대로
    await router.push('/stock-dashboard?tab=market&sub=news')
    await w.vm.$nextTick()
    expect([w.vm.activeGnbTab, w.vm.discoverGroup, w.vm.discoverListTab]).toEqual(['market', 'list', 'leaders'])
  })
})

/**
 * 위험 공시 꼬리표가 화면에서 사라지지 않는다(2026-12-24).
 * 재현: 💎저평가 카드는 꼬리표를 앞에서 네 개만 그렸다. 만점 종목은 꼬리표가 이미 넷이라 맨 뒤에 붙는 '⚠리스크공시'(최근 석 달
 * 유상증자·거래정지·상장적격성 심사 같은 공시)가 늘 잘렸고, 폰(600px 이하)에서는 꼬리표 줄 전체가 숨겨져 있었다.
 */
describe('💎저평가 카드의 위험 공시 표시', () => {
  const src = readFileSync(join(process.cwd(), 'src/views/StockTradingDashboardV2.vue'), 'utf8')

  it('재현: 꼬리표가 다섯이면 경고를 앞에 놓고 나머지를 자른다', () => {
    const tags = ['PBR저평가', '우량+저평가', '저부채', '흑자+자본정상', '⚠리스크공시']
    expect(Comp.methods.cardTags(tags, 4)).toEqual(['⚠리스크공시', 'PBR저평가', '우량+저평가', '저부채'])
    expect(src).not.toMatch(/rec\.tags \|\| \[\]\)\.slice/)
    expect(src).toContain("'rec-tag-warn': isWarnTag(tag)")
  })

  it('재현: 경고 꼬리표가 일반 꼬리표와 같은 회색이었다 — 공용 회색 규칙이 화면의 빨간색을 덮었다(9/10~12/28)', () => {
    const ws = readFileSync(join(process.cwd(), 'src/assets/css/workstation.css'), 'utf8').replace(/\r/g, '')
    const grey = ws.indexOf('.v2-dashboard .rec-tag,')
    const warn = ws.search(/\.v2-dashboard \.rec-tag-warn,\n\.v2-dashboard \.cc-tag-warn \{[^}]*color: #fca5a5 !important;/)
    expect(grey).toBeGreaterThan(-1)
    expect(warn).toBeGreaterThan(grey)   // 같은 무게라 뒤에 와야 이긴다
  })

  it('등락률 0% 를 오른 것처럼 빨간색으로 칠하지 않는다 — 목록·관심종목·시간대 카드', () => {
    expect(src).not.toMatch(/(rec|item|sig)\.changeRate\)? >= 0 \? 'positive'/)
    expect(Comp.methods.signClass(0)).toBe('')
    expect(Comp.methods.signedPercentOrDash(0)).toBe('0.00%')
  })

  it('재현: 폰 화면에서도 경고 꼬리표는 보인다 — 숨기는 건 일반 꼬리표만', () => {
    expect(src).not.toMatch(/\.rec-tags \{ display: none; \}/)
    expect(src).toMatch(/\.rec-tag:not\(\.rec-tag-warn\) \{ display: none; \}/)
  })
})
