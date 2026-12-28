<template>
  <!-- 종목 상세 '트레이딩 지표' 탭 — 관찰용. 매수·매도 판단은 결론 카드 하나가 한다(2026-12-28: '종합 분석' 점수·매수 권유 제거) -->
  <div class="ti">
    <div class="ti-top">
      <p class="ti-note">관찰용 참고 지표입니다. 매수·매도 판단은 맨 위 결론 카드에 있습니다.</p>
      <DataFreshness :lastUpdated="lastUpdated" :isRefreshing="isRefreshing" :nextRefreshIn="nextRefreshIn" @refresh="refresh" />
    </div>

    <section class="ti-card">
      <h2>이 종목</h2>
      <div class="ti-cols">
        <article class="ti-box" data-test="vwap">
          <h3>하루 평균 체결가 <small>VWAP</small></h3>
          <p v-if="vwap.state === 'loading'" class="ti-muted">불러오는 중…</p>
          <p v-else-if="vwap.state === 'failed'" class="ti-muted">
            불러오지 못했습니다 <button type="button" class="ti-retry" @click="loadVwap">다시 시도</button>
          </p>
          <p v-else-if="vwap.data.vwap == null" class="ti-muted">{{ vwap.data.interpretation || '값이 없습니다' }}</p>
          <template v-else>
            <div class="ti-value">{{ won(vwap.data.vwap) }}</div>
            <div class="ti-sub">
              현재가 {{ won(vwap.data.currentPrice) }}
              <b :class="direction(vwap.data.deviation)">{{ signedPercentOrDash(vwap.data.deviation) }}</b>
            </div>
            <p class="ti-text">{{ vwap.data.interpretation }}</p>
            <p v-if="!vwap.data.reliable" class="ti-caution">장 초반이라 거래가 적습니다 — 크게 움직일 수 있는 값입니다.</p>
          </template>
        </article>

        <article class="ti-box" data-test="divergence">
          <h3>
            RSI 다이버전스
            <select v-model.number="lookback" aria-label="비교 기간" @change="loadDivergence">
              <option v-for="d in LOOKBACK_CHOICES" :key="d" :value="d">{{ d }}거래일</option>
            </select>
          </h3>
          <p v-if="divergence.state === 'loading'" class="ti-muted">불러오는 중…</p>
          <p v-else-if="divergence.state === 'failed'" class="ti-muted">
            불러오지 못했습니다 <button type="button" class="ti-retry" @click="loadDivergence">다시 시도</button>
          </p>
          <template v-else>
            <!-- 유형이 비어 있으면 모르는 것이다(일봉 조회 실패·종가 부족) — '없음'이라 하지 않는다 -->
            <div v-if="divergence.data.type" class="ti-value">{{ divergenceLabel(divergence.data.type) }}</div>
            <div v-if="divergence.data.currentRsi != null" class="ti-sub">
              RSI(14) {{ Number(divergence.data.currentRsi).toFixed(1) }} <span class="ti-muted">지금 시세까지</span>
            </div>
            <p class="ti-text">{{ divergence.data.interpretation }}</p>
          </template>
          <details class="ti-help">
            <summary>다이버전스란?</summary>
            주가는 앞 고점보다 높은데 RSI 는 낮아졌으면 '하락', 주가는 앞 저점보다 낮은데 RSI 는 높아졌으면 '상승'이라 부릅니다.
            움직이는 힘이 약해졌는지 보는 모양이고, 방향을 맞힌다는 검증은 없습니다.
          </details>
        </article>
      </div>
    </section>

    <section class="ti-card">
      <h2>미국 지수 선물</h2>
      <div class="ti-cols">
        <article v-for="f in futures" :key="f.key" class="ti-box" :data-test="f.key">
          <h3>{{ f.name }} <small>{{ f.symbol }}</small></h3>
          <p v-if="f.box.state === 'loading'" class="ti-muted">불러오는 중…</p>
          <p v-else-if="f.box.state === 'failed'" class="ti-muted">불러오지 못했습니다</p>
          <template v-else>
            <div class="ti-value">{{ number(f.box.data.price) }}</div>
            <div class="ti-sub"><b :class="direction(f.box.data.changeRate)">{{ signedPercentOrDash(f.box.data.changeRate) }}</b></div>
            <p v-if="f.box.data.tradingHalt" class="ti-caution">봇의 매수 보류 기준에 닿았습니다.</p>
          </template>
        </article>
        <article class="ti-box" data-test="halt">
          <h3>글로벌 악재 필터</h3>
          <p v-if="halt.state === 'loading'" class="ti-muted">불러오는 중…</p>
          <!-- 못 받았으면 '악재 없음'이 아니다(2026-10-03) -->
          <p v-else-if="halt.state === 'failed'" class="ti-muted">확인 불가 — 필터 상태를 불러오지 못했습니다</p>
          <p v-else :class="halt.data.shouldHaltBuying ? 'ti-caution' : 'ti-text'">{{ halt.data.message }}</p>
        </article>
      </div>
    </section>

    <section class="ti-card" data-test="sectors">
      <h2>섹터 등락률</h2>
      <p v-if="sectors.state === 'loading'" class="ti-muted">불러오는 중…</p>
      <p v-else-if="sectors.state === 'failed'" class="ti-muted">불러오지 못했습니다</p>
      <template v-else>
        <p class="ti-muted">섹터에 담긴 종목들의 평균. 장이 닫혀 있으면 마지막 거래일 값입니다.</p>
        <div class="ti-cols">
          <div v-for="col in sectorColumns" :key="col.key" class="ti-box" :data-test="'sector-' + col.key">
            <h3>{{ col.title }}</h3>
            <div v-for="s in col.rows" :key="s.sectorCode" class="ti-sector">
              <div class="ti-sector-main">
                <span>{{ s.sectorName }}</span>
                <b :class="direction(s.averageChangeRate)">{{ signedPercentOrDash(s.averageChangeRate) }}</b>
              </div>
              <button v-if="s.leadingStockCode" type="button" class="ti-stock" @click="$router.push(`/stock/${s.leadingStockCode}`)">
                등락률이 가장 높은 종목 <span>{{ s.leadingStockName }}</span>
                <span :class="direction(s.leadingStockChange)">{{ signedPercentOrDash(s.leadingStockChange) }}</span>
              </button>
            </div>
          </div>
        </div>
      </template>
    </section>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { tradingIndicatorAPI } from '../utils/api'
import DataFreshness from '../components/DataFreshness.vue'
import { signedPercentOrDash } from '../utils/marketDataLabels'

// 종목이 바뀌면 부모가 key 로 새로 띄운다 — 앞 종목의 늦은 응답이 섞이지 않는다
const props = defineProps({ stockCode: { type: String, required: true } })

const REFRESH_SECONDS = 60
const LOOKBACK_CHOICES = [20, 40, 60]

const box = () => reactive({ state: 'loading', data: null })
const vwap = box()
const divergence = box()
const nasdaq = box()
const sp500 = box()
const halt = box()
const sectors = box()

const lookback = ref(40)
const lastUpdated = ref(null)
const isRefreshing = ref(false)
const nextRefreshIn = ref(REFRESH_SECONDS)

const futures = [
  { key: 'nasdaq', name: '나스닥 100', symbol: 'NQ=F', box: nasdaq },
  { key: 'sp500', name: 'S&P 500', symbol: 'ES=F', box: sp500 }
]
const sectorColumns = computed(() => [
  { key: 'top', title: '상위', rows: sectors.data?.topSectors ?? [] },
  { key: 'bottom', title: '하위', rows: sectors.data?.bottomSectors ?? [] }
])

/** 한 칸을 읽는다 — 실패는 그 칸만 실패로 둔다. 받았으면 true. 다시 물은 뒤 늦게 온 앞의 답은 버린다. */
const load = async (target, request, usable = (d) => d != null) => {
  const turn = target.turn = (target.turn || 0) + 1
  try {
    const { data } = await request()
    if (turn !== target.turn) return false
    if (!data?.success || !usable(data.data)) throw new Error('응답이 비었다')
    target.data = data.data
    target.state = 'ready'
    return true
  } catch (error) {
    if (turn !== target.turn) return false
    console.error('트레이딩 지표 조회 실패:', error)
    target.data = null
    target.state = 'failed'
    return false
  }
}
const loadVwap = () => load(vwap, () => tradingIndicatorAPI.getVwap(props.stockCode))
const loadDivergence = () => load(divergence, () => tradingIndicatorAPI.detectDivergenceByStock(props.stockCode, lookback.value))
const loadMinute = () => Promise.all([
  loadVwap(),
  load(nasdaq, () => tradingIndicatorAPI.getNasdaqFutures()),
  load(sp500, () => tradingIndicatorAPI.getSP500Futures()),
  load(halt, () => tradingIndicatorAPI.checkGlobalHalt()),
  // 서버는 섹터를 못 만들면 200 + 빈 목록을 준다 — 빈 목록도 실패다
  load(sectors, () => tradingIndicatorAPI.getLeadingSectors(), (d) => d?.topSectors?.length > 0)
])

/** 갱신 시각은 하나라도 받았을 때만 찍는다. 일봉으로 보는 다이버전스는 1분마다 바뀌지 않으므로 처음과 직접 누를 때만. */
const run = async (withDaily) => {
  if (isRefreshing.value) return
  isRefreshing.value = true
  const [daily, minute] = await Promise.all([withDaily ? loadDivergence() : false, loadMinute()])
  isRefreshing.value = false
  nextRefreshIn.value = REFRESH_SECONDS
  if (daily || minute.some(Boolean)) lastUpdated.value = new Date()
}
const refresh = () => run(true)

let timer = null
onMounted(() => {
  refresh()
  timer = setInterval(() => {
    if (document.hidden) return
    if (nextRefreshIn.value > 1) nextRefreshIn.value--
    else run(false)
  }, 1000)
})
onBeforeUnmount(() => clearInterval(timer))

const number = (v) => (v == null ? '-' : new Intl.NumberFormat('ko-KR').format(v))
const won = (v) => (v == null ? '-' : `${number(v)}원`)
const direction = (v) => (v == null || Number(v) === 0 ? '' : Number(v) > 0 ? 'ti-up' : 'ti-down')
/** 서버 유형(BEARISH_REGULAR·BULLISH_REGULAR·NONE) → 한국어. */
const divergenceLabel = (type) => (type.startsWith('BEARISH') ? '하락 다이버전스' : type.startsWith('BULLISH') ? '상승 다이버전스' : '없음')
</script>

<style scoped>
.ti { display: grid; gap: 12px; color: var(--text-primary); }
.ti-top { display: flex; align-items: center; justify-content: space-between; gap: 8px 12px; flex-wrap: wrap; }
.ti-note { margin: 0; font-size: .8125rem; color: var(--text-secondary); word-break: keep-all; }
.ti-card { padding: 14px; border: 1px solid rgba(255, 255, 255, .08); border-radius: 12px; background: var(--surface-card); }
.ti-card h2 { margin: 0 0 10px; font-size: 1rem; font-weight: 700; color: var(--text-primary); }
.ti-cols { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 240px), 1fr)); gap: 10px; }
.ti-box { min-width: 0; padding: 12px; border-radius: 10px; background: rgba(255, 255, 255, .04); }
.ti-box h3 { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin: 0 0 8px; font-size: .8125rem; font-weight: 600; color: var(--text-secondary); }
.ti-box h3 small { font-size: .6875rem; color: var(--text-muted); }
.ti-box select {
  width: auto; min-height: 32px; margin-left: auto; padding: 4px 8px; border: 1px solid rgba(255, 255, 255, .14); border-radius: 6px;
  background: var(--surface-card); color: var(--text-primary); font-size: .75rem;
}
.ti-value { font-size: 1.25rem; font-weight: 700; font-variant-numeric: tabular-nums; color: var(--text-primary); }
.ti-sub { margin-top: 2px; font-size: .8125rem; color: var(--text-secondary); font-variant-numeric: tabular-nums; }
.ti-text, .ti-caution, .ti-muted { margin: 6px 0 0; font-size: .8125rem; line-height: 1.5; word-break: keep-all; overflow-wrap: break-word; }
.ti-text { color: var(--text-secondary); }
.ti-muted { color: var(--text-muted); }
.ti-sub .ti-muted { margin: 0; font-size: .75rem; }
.ti-card > .ti-muted { margin: 0 0 10px; }
.ti-caution { color: #fbbf24; }
.ti-up { color: var(--stock-up, #f87171); }
.ti-down { color: var(--stock-down, #60a5fa); }
.ti-retry {
  min-height: 32px; margin-left: 6px; padding: 4px 10px; border: 1px solid rgba(255, 255, 255, .18); border-radius: 6px;
  background: transparent; color: var(--text-primary); font-size: .75rem; cursor: pointer;
}
.ti-help { margin-top: 8px; font-size: .75rem; line-height: 1.55; color: var(--text-muted); word-break: keep-all; }
.ti-help summary { cursor: pointer; color: var(--text-secondary); }
.ti-sector + .ti-sector { margin-top: 8px; padding-top: 8px; border-top: 1px solid rgba(255, 255, 255, .06); }
.ti-sector-main { display: flex; justify-content: space-between; gap: 8px; font-size: .875rem; font-variant-numeric: tabular-nums; }
.ti-stock {
  display: flex; flex-wrap: wrap; gap: 4px 6px; width: 100%; min-height: 32px; padding: 4px 0; border: 0; background: transparent;
  color: var(--text-muted); font-size: .75rem; text-align: left; cursor: pointer; align-items: center;
}
.ti-stock span:first-of-type { color: var(--text-secondary); text-decoration: underline; text-underline-offset: 2px; }
</style>
