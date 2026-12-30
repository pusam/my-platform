<template>
  <!-- 👑 주도주 목록(2026-11-19) — 시가총액 1조 원 이상, 20거래일 평균 거래대금 순. 표시 전용: 추천 점수·봇·시그널과 무관하고
       '사라'는 신호가 아니다(성과 검증 전). 저장된 결과만 읽는다 — 60초마다 다시 읽지 않는다(하루 한 번 바뀐다). -->
  <div id="briefing-section-leaders" class="top-rec section-card leaders-card">
    <div class="section-title-row">
      <h2><span class="section-icon">👑</span> 주도주 TOP {{ items.length || limit }}</h2>
      <span v-if="basisLabel" class="leaders-basis-date" :class="{ stale: isStale }">{{ basisLabel }}</span>
    </div>
    <p class="leaders-basis">{{ LEADERS_LIST_BASIS }}</p>
    <ListPerformanceLine v-if="items.length" :performance="performance" peer-label="1조 원 이상 전체" />

    <div v-if="loading && !items.length" class="leaders-state">불러오는 중…</div>

    <template v-else-if="items.length">
      <div class="leaders-row leaders-head" aria-hidden="true">
        <span class="c-rank">#</span>
        <span class="c-name">종목</span>
        <span class="c-num">시가총액</span>
        <span class="c-num">PER · PBR</span>
        <span class="c-num">20일 평균 거래대금</span>
        <span class="c-num">20거래일</span>
        <span class="c-num">60거래일</span>
        <span class="c-num c-net">{{ netHeader }}</span>
      </div>
      <ol class="leaders-list">
        <li v-for="it in items" :key="it.stockCode">
          <button type="button" class="leaders-row leaders-item" @click="open(it.stockCode)">
            <span class="c-rank">{{ it.rank }}</span>
            <span class="c-name">
              <span class="leaders-name">{{ it.stockName }}</span>
              <span v-if="it.market" class="leaders-market">{{ it.market }}</span>
              <span v-for="p in [priceOf(it)]" v-show="p.price" :key="it.stockCode" class="leaders-price">{{ Number(p.price).toLocaleString('ko-KR') }}원
                <b v-if="p.change != null" :class="signClass(p.change)">{{ signedPctLabel(p.change) }}</b></span>
            </span>
            <span class="c-num c-cap" data-label="시총">{{ eokLabel(it.marketCapEok) }}</span>
            <span class="c-num c-per" data-label="PER · PBR">{{ leadersMultiplesCell(it) }}</span>
            <span class="c-num c-value" data-label="하루 거래">{{ eokLabel(it.avgTradedValueEok) }}</span>
            <span class="c-num c-r20" data-label="20거래일" :class="signClass(it.return20d)">{{ signedPctLabel(it.return20d) }}</span>
            <span class="c-num c-r60" data-label="60거래일" :class="signClass(it.return60d)">{{ signedPctLabel(it.return60d) }}</span>
            <span class="c-num c-net" data-label="외국인+기관" :class="signClass(it.netBuyEok)">{{ netCell(it) }}</span>
            <QuarterResultLine class="c-quarter" :stock-code="it.stockCode" :quarters="quarters" />
          </button>
        </li>
      </ol>
      <p class="leaders-foot">
        <template v-if="oldestQuote">등락률이 붙은 이름 옆 값은 오늘 {{ oldestQuote }} 이후 시세, 없는 값은 </template><template v-else>이름 옆 값은 </template>기준일 {{ closeFinal ? '종가' : '저녁 시세' }} · 순위를 매긴 {{ rankedCount }}종목 중 위 {{ items.length }}개(우선주·ETF 제외, 거래대금은 KRX 정규장) · PER 은 최근 4분기 이익, PBR 은 최근 분기 자본으로 나눈 값(재무 수집 때 주가,
        일부는 최근 결산 기준) · 등락은 기준일 종가를 20·60거래일 전 종가와 견준 값(수정주가) ·
        하루 거래는 20거래일 평균 · {{ netHeader }} 값은 수급 확정치 표의 순매수 합이며 표에 없는 종목은 '-' 입니다<template v-if="quarterNote"> · {{ quarterNote }}</template><template v-if="!closeFinal"> ·
        기준일 값은 저녁 시세이고 다음 거래일 아침에 정규장 종가로 다시 계산합니다</template>
      </p>
    </template>

    <!-- 조회 실패를 '아직 계산 전'으로 보이지 않는다(§4c) -->
    <div v-else-if="unavailable" class="leaders-state">주도주 목록을 불러오지 못했습니다<br><small>잠시 뒤 다시 열어 주세요</small></div>
    <div v-else class="leaders-state">주도주 목록을 아직 계산하지 않았습니다<br><small>매일 아침 8시 20분쯤 전 거래일 종가 기준으로 갱신됩니다</small></div>
  </div>
</template>

<script>
import { recommendationAPI } from '../../utils/api'
import ListPerformanceLine from './ListPerformanceLine.vue'
import QuarterResultLine from './QuarterResultLine.vue'
import {
  LEADERS_LIST_BASIS, leadersBasisLabel, leadersNetHeader, leadersNetCell, leadersMultiplesCell, eokLabel, signedPctLabel, signClass,
  quarterResultNote
} from '../../utils/marketDataLabels'
import { quoteReader, liveQuote } from '../../utils/liveQuotes'

export default {
  name: 'SectionLeaders',
  components: { ListPerformanceLine, QuarterResultLine },
  emits: ['open-stock'],
  props: {
    limit: { type: Number, default: 20 },
    // 장이 열려 있다(08:00~20:00, 늦게 여는 날·휴장일은 허브가 안다) — 이때만 지금 시세를 읽는다(2026-12-30)
    trading: { type: Boolean, default: false }
  },
  data() {
    return {
      list: null,
      // 이 목록의 지난 성적(2026-12-28) — 아직 재지 않았으면 null
      performance: null,
      // 종목별 최근 분기 이익(2026-12-28) — 서버가 주지 않았으면 null
      quarters: null,
      // 종목별 지금 시세(code → {price, change, at}) — 장이 열린 동안만 채운다
      quotes: {},
      loading: false,
      // 조회 실패 — 보여 줄 목록이 없을 때만 켠다(받아 둔 목록이 있으면 그대로 보인다)
      unavailable: false,
      LEADERS_LIST_BASIS
    }
  },
  computed: {
    items() {
      return (this.list && Array.isArray(this.list.items)) ? this.list.items : []
    },
    isStale() {
      return !!(this.list && this.list.stale === true)
    },
    closeFinal() {
      return !(this.list && this.list.closeFinal === false)
    },
    basisLabel() {
      return leadersBasisLabel(this.list && this.list.basisDate, this.isStale, this.closeFinal)
    },
    netHeader() {
      return leadersNetHeader(this.list)
    },
    quarterNote() {
      return quarterResultNote(this.quarters)
    },
    windowDays() {
      return Number(this.list && this.list.windowDays) || 20
    },
    rankedCount() {
      return Number(this.list && this.list.rankedCount) || this.items.length
    },
    /** 보이는 시세 가운데 가장 먼저 받은 것의 시각('13:31') — 하나도 없으면 null. */
    oldestQuote() {
      const at = this.items.map((it) => liveQuote(this.quotes[it.stockCode])?.at).filter(Boolean).sort()[0]
      return at ? at.slice(11, 16) : null
    }
  },
  watch: {
    trading() {
      this.readPrices()
    }
  },
  mounted() {
    this.load().then(() => this.readPrices())
  },
  beforeUnmount() {
    this._quoteReader?.stop()
  },
  methods: {
    eokLabel,
    signedPctLabel,
    signClass,
    leadersMultiplesCell,
    netCell(item) {
      return leadersNetCell(item, this.windowDays)
    },
    /** 이름 옆 가격 — 지금 시세(등락률과 함께), 없으면 기준일 종가. */
    priceOf(item) {
      return liveQuote(this.quotes[item.stockCode]) || { price: item.closePrice, change: null }
    },
    /** 보이는 종목의 지금 시세를 읽는다 — 장이 열린 동안만. 허브가 60초마다 부르고 실제로는 5분에 한 번 읽는다. */
    readPrices() {
      if (!this.trading) return
      this._quoteReader ??= quoteReader((code, quote) => { this.quotes = { ...this.quotes, [code]: quote } })
      this._quoteReader.read(this.items.map((it) => it.stockCode))
    },
    /** 목록을 읽는다. 받았으면 true. 실패해도 받아 둔 목록은 지우지 않는다. */
    async load() {
      if (this.loading) return false
      this.loading = true
      try {
        const res = await recommendationAPI.getLeaders(this.limit)
        const body = (res && res.data) || res
        // 서버가 조회 실패라고 말하면(dataAvailable=false) 빈 목록을 '아직 계산 전'으로 보이지 않는다(§4c)
        if (!body || body.dataAvailable === false) {
          if (!this.items.length) this.unavailable = true
          return false
        }
        this.list = body.data || null
        this.performance = body.performance || null
        this.quarters = body.quarter || null
        this.unavailable = false
        return true
      } catch {
        if (!this.items.length) this.unavailable = true
        return false
      } finally {
        this.loading = false
      }
    },
    open(code) {
      if (code) this.$emit('open-stock', code)
    }
  }
}
</script>

<style scoped>
.section-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 12px;
}
.section-title-row h2 {
  margin: 0;
  font-size: 16px;
  font-weight: 700;
  color: rgba(255, 255, 255, 0.95);
}
.section-icon { margin-right: 6px; }

.leaders-basis-date {
  flex-shrink: 0;
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 4px;
  color: rgba(255, 255, 255, 0.6);
  background: rgba(255, 255, 255, 0.06);
  white-space: nowrap;
}
.leaders-basis-date.stale {
  color: #f59e0b;
  background: rgba(245, 158, 11, 0.1);
}

.leaders-basis,
.leaders-foot {
  margin: 0 0 10px;
  font-size: 0.75rem;
  line-height: 1.5;
  color: var(--text-muted, #8a95a3);
  word-break: keep-all;
  overflow-wrap: break-word;
}
.leaders-foot { margin: 10px 0 0; }

.leaders-state {
  text-align: center;
  padding: 32px 16px;
  color: rgba(255, 255, 255, 0.55);
  font-size: 13px;
  line-height: 1.6;
}
.leaders-state small { color: var(--text-muted, #8a95a3); }

.leaders-list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.leaders-row {
  display: grid;
  grid-template-columns: 32px minmax(0, 1.7fr) minmax(0, 0.9fr) minmax(0, 1.4fr) repeat(3, minmax(0, 1fr)) minmax(0, 1.4fr);
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 9px 8px;
  text-align: left;
}
.leaders-head {
  padding-top: 4px;
  padding-bottom: 6px;
  font-size: 11px;
  font-weight: 600;
  color: var(--text-muted, #8a95a3);
  border-bottom: 1px solid var(--border-light, #202832);
}
.leaders-item {
  border: 0;
  border-bottom: 1px solid var(--border-light, #202832);
  border-radius: 5px;
  background: transparent;
  color: var(--text-primary, #edf1f5);
  font: inherit;
  font-size: 13px;
  cursor: pointer;
  transition: background 0.15s;
}
.leaders-list li:last-child .leaders-item { border-bottom-color: transparent; }
.leaders-item:hover { background: rgba(255, 255, 255, 0.05); }
.leaders-item:focus-visible {
  outline: 2px solid var(--primary-start, #8b93ff);
  outline-offset: -2px;
}

.c-rank {
  font-weight: 800;
  color: #f59e0b;
  text-align: center;
  font-variant-numeric: tabular-nums;
}
.leaders-list li:first-child .c-rank { color: #ef4444; }
.c-name {
  display: flex;
  align-items: baseline;
  gap: 6px;
  min-width: 0;
}
.leaders-name {
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.leaders-market {
  flex-shrink: 0;
  font-size: 11px;
  color: var(--text-muted, #8a95a3);
}
.leaders-price {
  flex-shrink: 0;
  font-size: 12px;
  color: rgba(255, 255, 255, 0.75);
  font-variant-numeric: tabular-nums;
}
.c-num {
  text-align: right;
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.c-value { font-weight: 700; }
.c-quarter {
  grid-column: 2 / -1;
  margin-top: -4px;
  font-size: 12px;
  color: var(--text-muted, #8a95a3);
}
.c-num.positive, .leaders-price .positive { color: var(--stock-up, #f87171); }
.c-num.negative, .leaders-price .negative { color: var(--stock-down, #60a5fa); }

/* 좁은 화면 — 머리 줄을 숨기고 종목마다 세 줄(분기 이익이 있으면 네 줄)로 접는다(가로 스크롤 없음). 등락·순매수는 오른쪽 끝에 맞춰 위아래로 견준다.
   예전엔 값들이 이어 붙어 줄바꿈돼 종목마다 네 줄이었고 등락률의 자리가 서로 달랐다(2026-12-28) */
@media (max-width: 760px) {
  .leaders-head { display: none; }
  .leaders-item {
    grid-template-columns: 22px auto minmax(0, 1fr) auto;
    grid-template-areas: 'rank name name r20' '. cap value r60' '. per per net' '. quarter quarter quarter';
    align-items: baseline;
    gap: 2px 6px;
    padding: 9px 4px;
  }
  .leaders-item .c-rank { grid-area: rank; text-align: left; }
  .leaders-item .c-name { grid-area: name; flex-wrap: wrap; row-gap: 0; }   /* 이름이 길면 줄이지 않고 가격을 다음 줄로 */
  .leaders-item .leaders-market { display: none; }   /* 가격 자리(2026-12-30) — '엔키화이트햇'이 '엔키화이…'로 잘렸다 */
  .leaders-item .c-cap { grid-area: cap; }
  .leaders-item .c-value { grid-area: value; font-weight: 500; }
  .leaders-item .c-per { grid-area: per; }
  .leaders-item .c-r20 { grid-area: r20; }
  .leaders-item .c-r60 { grid-area: r60; }
  .leaders-item .c-net { grid-area: net; }
  .leaders-item .c-quarter { grid-area: quarter; margin-top: 0; }
  .leaders-item .c-num { font-size: 12px; }
  .leaders-item .c-cap,
  .leaders-item .c-value,
  .leaders-item .c-per { text-align: left; }
  .leaders-item .c-per { white-space: normal; }   /* 순매수 칸에 '(19일치)'가 붙으면 자리가 모자라 글자가 겹쳤다 */
  .leaders-item .c-num::before {
    content: attr(data-label) ' ';
    color: var(--text-muted, #8a95a3);
    font-weight: 400;
  }
}
</style>
