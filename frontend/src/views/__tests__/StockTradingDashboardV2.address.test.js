import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { h, nextTick } from 'vue'
import { mount, flushPromises } from '@vue/test-utils'
import { createRouter, createMemoryHistory, RouterView } from 'vue-router'
import Hub from '../StockTradingDashboardV2.vue'
import { KEEP_SCROLL } from '../../utils/scrollPosition'

vi.mock('../../utils/api', async (orig) => {
  const real = await orig()
  const quiet = () => new Proxy({}, { get: () => () => Promise.resolve({ data: { success: false, data: null } }) })
  return Object.fromEntries(Object.keys(real).map(k => [k, /API$/.test(k) ? quiet() : real[k]]))
})

/**
 * 보던 탭·목록이 주소에 남는다(2026-12-28).
 *
 * <p>재현: 허브는 고른 탭을 컴포넌트 안에만 두었는데 종목 상세는 다른 화면이라, 발굴 › 주도주에서 종목을 하나 보고 뒤로 오면
 * 허브가 새로 만들어지며 '오늘' 탭 맨 위로 돌아갔다 — 목록의 종목을 차례로 눌러 볼 수가 없었다. 새로고침도 같았다.
 */
const Detail = { render: () => h('p', '종목 상세') }
const stubs = {
  GlobalNav: true, DataFreshness: true, SectionMarketMap: true, SectionQuantTa: true, SectionLiveSurge: true, SectionBacktest: true,
  SectionJudgmentBoard: true, SectionLeaders: true, ListPerformanceLine: true, StockSearchModal: true, SectionTotalRecommendation: true,
  TodayBriefingTab: true, AiStrategyDashboardPage: true, EarningsScreenerPage: true, SectorTradingPage: true, InvestorAnalysisPage: true,
  MarketTimingPage: true, NewsPage: true, PaperTradingPage: true, GlobalFuturesPage: true, DashboardHeader: true
}

describe('보던 화면으로 돌아오기', () => {
  let router, history, app
  const hub = () => app.findComponent(Hub)
  const seen = () => {
    const v = hub().vm
    return v.activeGnbTab === 'discover' ? ['discover', v.discoverGroup, v.discoverGroup === 'deep' ? v.discoverSubTab : v.discoverListTab]
      : v.activeGnbTab === 'market' ? ['market', v.marketSubTab] : [v.activeGnbTab]
  }
  const tab = async (key) => { hub().findComponent({ name: 'DashboardHeader' }).vm.$emit('tab-change', key); await flushPromises() }
  const press = async (label) => {
    await hub().findAll('button.sub-tab-btn').find(b => b.text().includes(label)).trigger('click')
    await flushPromises()
  }
  const back = async () => { router.back(); await flushPromises(); await nextTick() }

  beforeEach(async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    window.scrollTo = vi.fn()
    history = createMemoryHistory()
    router = createRouter({ history, routes: [
      { path: '/user', component: { render: () => h('p', '홈') } },
      { path: '/stock-dashboard', component: Hub },
      { path: '/stock/:code', component: Detail } ] })
    await router.push('/user')
    await router.push('/stock-dashboard')
    app = mount({ render: () => h(RouterView) }, { global: { plugins: [router], stubs } })
    await flushPromises()
  })
  afterEach(() => { app.unmount(); vi.useRealTimers() })

  it("재현: 발굴 › 주도주에서 종목을 보고 뒤로 오면 그 목록이다 — 예전엔 '오늘' 탭이었다", async () => {
    await tab('discover')
    await press('주도주')
    await router.push('/stock/000660')
    await flushPromises()
    expect(app.text()).toContain('종목 상세')
    await back()
    expect(seen()).toEqual(['discover', 'list', 'leaders'])
  })

  it.each([
    ['발굴 › 저평가', async () => { await tab('discover') }, ['discover', 'list', 'value']],
    ['발굴 › 종합판단', async () => { await tab('discover'); await press('종합판단') }, ['discover', 'deep', 'board']],
    ['발굴 › 종합판단 → 저평가', async () => { await tab('discover'); await press('종합판단'); await press('저평가') }, ['discover', 'list', 'value']],
    ['시장 › 뉴스', async () => { await tab('market'); await press('뉴스') }, ['market', 'news']],
    ['매매', async () => { await tab('trade') }, ['trade']],
    ['발굴에 갔다가 오늘', async () => { await tab('discover'); await tab('today') }, ['today']]
  ])('%s 도 그대로 돌아온다', async (_, go, expected) => {
    await go()
    await router.push('/stock/000660')
    await flushPromises()
    await back()
    expect(seen()).toEqual(expected)
  })

  it("허브를 새로 열면 여전히 '오늘'이다 — 앞서 보던 탭을 기억해 따라가지 않는다", async () => {
    await tab('discover')
    await router.push('/user')
    await router.push('/stock-dashboard')
    await flushPromises()
    expect(seen()).toEqual(['today'])
  })

  it('탭을 여러 번 바꿔도 뒤로 가기는 한 번이면 앞 화면이다 — 방문 기록을 쌓지 않는다', async () => {
    await tab('market'); await tab('discover'); await press('주도주')
    await back()
    expect(router.currentRoute.value.path).toBe('/user')
  })

  it('목록을 바꿀 때 화면을 맨 위로 끌어올리지 않는다 — 시장 탭의 뉴스·글로벌 단추는 화면 아래쪽에 있다', async () => {
    const replace = vi.spyOn(router, 'replace')
    await tab('market'); await press('뉴스')
    expect(replace).toHaveBeenLastCalledWith({ query: { tab: 'market', sub: 'news' }, state: KEEP_SCROLL })
  })

  it('주소로 받은 화면은 그대로 둔다 — 처음 열 때 주소를 고쳐 쓰지 않는다(?tab=real 같은 값은 그 화면이 읽는다)', async () => {
    const replace = vi.spyOn(router, 'replace')
    await router.push('/user')
    await router.push('/stock-dashboard?tab=paper-trading')
    await flushPromises()
    expect(seen()).toEqual(['trade'])
    expect(replace).not.toHaveBeenCalled()
  })
})
