<template>
  <div class="section-card live-surge">
    <div class="section-title-row">
      <!-- '실시간'이 아니다 — 10분마다 확인하는 가집계이고, 오늘 값이 없으면 직전 거래일 값이 온다(2026-10-03).
           가집계는 정해진 시각에만 입력돼 값이 그때 계단처럼 뛴다 — 예전 이름표는 10분 동안의 흐름으로 읽혔다(2026-11-04). -->
      <h2><span class="section-icon">⚡</span> 장중 수급 급증 <small class="cadence" :title="SUPPLY_TALLY_NOTE">장중 가집계 변화</small></h2>
      <span class="meta">
        <span class="auto-refresh-badge" :class="{ active: isAutoRefresh }">
          <span class="status-dot"></span>
          <span v-if="isAutoRefresh">자동 갱신 ({{ nextRefresh }}s)</span>
          <span v-else class="inactive-text">장 외</span>
        </span>
        <button class="refresh-btn" :disabled="loading" @click="fetchSurge" title="수동 갱신">
          {{ loading ? '⏳' : '↻' }}
        </button>
      </span>
    </div>

    <div class="sub-controls">
      <div class="filter-item">
        <!-- 서버는 누적 순매수(netBuyAmount)로 거른다 — 카드의 '변화량'(직전 확인 대비)과 다른 값이다(2026-10-07).
             예전 이름표 '최소 변화량'이라 '100억 이상'을 짧은 시간에 100억 산 종목으로 읽었다. -->
        <label title="장 시작부터 쌓인 순매수 기준 — 카드의 '변화량'(직전 확인 대비)과 다르다">누적 순매수</label>
        <select v-model="minChange" @change="fetchSurge">
          <option :value="30">30억 이상</option>
          <option :value="50">50억 이상</option>
          <option :value="100">100억 이상</option>
          <option :value="200">200억 이상</option>
        </select>
      </div>
      <span class="last-update" v-if="lastUpdate">마지막: {{ lastUpdate }}</span>
    </div>

    <div class="investor-tabs">
      <button v-for="type in investorTypes" :key="type.value"
              :class="['tab-btn', { active: investor === type.value }]"
              @click="investor = type.value">
        {{ type.icon }} {{ type.label }}
      </button>
    </div>

    <div v-if="loading && !currentStocks.length" class="loading-state">
      <div v-for="i in 4" :key="'sk-'+i" class="skel-row"></div>
    </div>

    <template v-else-if="currentStocks.length > 0">
    <!-- 전부 한 주기 넘게 갱신이 없으면(수집 지연) 섹션에 한 번만 말한다 — 카드마다 반복하지 않는다 -->
    <p v-if="allPreviousSession" class="surge-stale-note" role="status">
      ⚠ 오늘 장중 수집 전입니다 — 아래는 직전 거래일({{ latestSnapshotLabel }}) 가집계입니다. 확정치와 다를 수 있습니다(시장 탭 매매 동향).
    </p>
    <p v-else-if="allOutdated" class="surge-stale-note" role="status">
      ⚠ 수집이 한 주기(10분) 넘게 지연되고 있습니다 — 아래는 {{ latestSnapshotLabel }} 기준 값입니다.
    </p>
    <div class="stocks-grid">
      <div v-for="stock in visibleStocks" :key="stock.stockCode"
           :class="['stock-card', 'surge-card', stock.surgeLevel?.toLowerCase(), getTrendClass(stock.trendStatus), { common: investor === 'COMMON', outdated: stock.outdated }]"
           role="button" tabindex="0" :aria-label="cardLabel(stock)"
           @click="goStock(stock.stockCode)"
           @keydown.enter.self="goStock(stock.stockCode)"
           @keydown.space.self.prevent="goStock(stock.stockCode)">
        <div class="surge-badge-label" :class="stock.surgeLevel?.toLowerCase()"
             v-if="shouldShowHotBadge(stock)">
          {{ getSurgeLevelText(stock.surgeLevel) }}
        </div>
        <div class="trend-badge" :class="getTrendClass(stock.trendStatus)"
             v-if="stock.trendStatus && stock.trendStatus !== 'NORMAL' && stock.trendStatusName">
          {{ getTrendIcon(stock.trendStatus) }} {{ stock.trendStatusName }}
        </div>
        <div class="stock-header">
          <div class="stock-info">
            <span class="card-stock-name">{{ stock.stockName }}</span>
            <span class="card-stock-code">{{ stock.stockCode }}</span>
            <!-- 낡음은 글자로 말한다 — 흐리게만 하면 읽기 어렵고(대비 2.5) 왜 흐린지도 모른다(2026-10-01) -->
            <span v-if="stock.outdated && !allOutdated" class="stale-tag">
              ⏱ 갱신 지연{{ snapshotLabel(stock) ? ' · ' + snapshotLabel(stock) + ' 기준' : '' }}
            </span>
          </div>
          <div class="rank-info">
            <span class="current-rank">#{{ stock.currentRank }}</span>
            <span class="rank-change-badge" :class="getRankChangeClass(stock.rankChange)" v-if="stock.rankChange">
              {{ formatRankChange(stock.rankChange) }}
            </span>
          </div>
        </div>
        <div class="stock-details">
          <div class="detail-row highlight">
            <!-- 직전 거래일 순매수면 이름표에 날짜 — 현재가·등락률은 오늘 실시간이라 카드만 보면 한 쌍처럼 읽혔다(2026-10-06) -->
            <span class="label">{{ investor === 'COMMON' ? '합산 순매수' : '누적 순매수' }}{{ netBuyDateSuffix(stock) }}</span>
            <span class="value amount" :class="getAmountClass(stock.netBuyAmount)">
              {{ stock.formattedNetBuyAmount || '-' }}
            </span>
          </div>
          <template v-if="investor === 'COMMON'">
            <div class="detail-row foreign-row">
              <span class="label">🌍 외국인</span>
              <span class="value" :class="getAmountClass(stock.foreignNetBuy)">
                {{ stock.formattedForeignNetBuy || '-' }}
              </span>
            </div>
            <div class="detail-row institution-row">
              <span class="label">🏢 기관</span>
              <span class="value" :class="getAmountClass(stock.institutionNetBuy)">
                {{ stock.formattedInstitutionNetBuy || '-' }}
              </span>
            </div>
          </template>
          <!-- 카드는 그리드로 나란히 놓인다 — 결측이라고 행을 없애면 옆 카드와 라벨 높이가 어긋나
               가로로 훑어 비교할 수 없다. 자리는 남기고 '-'(§4c: 결측을 값으로 위장하지 않되 숨기지도 않음). -->
          <div class="detail-row" v-if="investor !== 'COMMON'">
            <span class="label" title="직전 확인 대비 — 가집계가 입력되는 시각에 한꺼번에 뛴다. 그 시간 동안의 매수가 아니다">변화량</span>
            <span class="value" :class="hasFormattedChange(stock.formattedChangeAmount) ? getAmountClass(stock.amountChange) : 'missing'">
              {{ hasFormattedChange(stock.formattedChangeAmount) ? stock.formattedChangeAmount : '-' }}
            </span>
          </div>
          <div class="detail-row">
            <!-- '현재가'는 시세 캐시의 실시간 값일 때만(2026-11-10) — 아니면 스냅샷 시각의 가격이다(11/10 08:18 어제 19:50 가격이 '현재가'였다) -->
            <span class="label">{{ stock.priceRealtime ? '현재가' : '가격' }}{{ priceAsOfSuffix(stock) }}</span>
            <span class="value" :class="{ missing: !stock.currentPrice }">
              {{ stock.currentPrice ? formatNumber(stock.currentPrice) + '원' : '-' }}
            </span>
          </div>
          <div class="detail-row">
            <span class="label">등락률{{ priceAsOfSuffix(stock) }}</span>
            <!-- 0%(보합)는 값이다 — 모를 때(null)만 '-'(2026-10-06) -->
            <span class="value rate" :class="stock.changeRate != null ? getRateClass(stock.changeRate) : 'missing'">
              {{ stock.changeRate != null ? formatRate(stock.changeRate) : '-' }}
            </span>
          </div>
        </div>
      </div>
    </div>
    <!-- 미리보기 — '오늘' 탭은 요약 화면이라 상위 몇 개만(휴대폰에서 카드 12장이 페이지의 73%였다, 2026-10-01) -->
    <button v-if="hiddenCount > 0 || expanded && previewCount > 0 && currentStocks.length > previewCount"
            type="button" class="surge-more" :aria-expanded="expanded ? 'true' : 'false'" @click="expanded = !expanded">
      {{ expanded ? '접기' : `나머지 ${hiddenCount}개 더 보기` }}
    </button>
    </template>

    <div v-else class="empty-msg">
      <p>수급 급증 종목이 없습니다.</p>
      <p class="hint">장중(09:10~15:20)에 자동 수집됩니다.</p>
    </div>
  </div>
</template>

<script>
import { investorAPI } from '../../utils/api'
import { SUPPLY_TALLY_NOTE } from '../../utils/marketDataLabels'

const REFRESH_MS = 30000

export default {
  name: 'SectionLiveSurge',
  props: {
    active: { type: Boolean, default: true },
    // 처음에 보여 줄 카드 수(0 = 전부). '오늘' 탭은 요약이라 상위 몇 개만 보이고 나머지는 '더 보기'.
    previewCount: { type: Number, default: 0 }
  },
  data() {
    return {
      SUPPLY_TALLY_NOTE,
      loading: false,
      expanded: false,
      investor: 'FOREIGN',
      minChange: 50,
      allStocks: {},
      lastUpdate: '',
      isAutoRefresh: false,
      nextRefresh: 30,
      _autoTimer: null,
      _countdownTimer: null,
      investorTypes: [
        { value: 'FOREIGN', label: '외국인', icon: '🌍' },
        { value: 'INSTITUTION', label: '기관', icon: '🏢' },
        { value: 'COMMON', label: '공통', icon: '🤝' }
      ]
    }
  },
  computed: {
    currentStocks() {
      return this.allStocks[this.investor] || []
    },
    // 서버의 outdated = 수집 한 주기를 건너뛴 값(InvestorSurgeDto.OUTDATED_AFTER_MINUTES)
    allOutdated() {
      const list = this.currentStocks
      return list.length > 0 && list.every(s => s.outdated)
    },
    // 서버의 previousSession = 오늘 이전 거래일 스냅샷(InvestorSurgeDto.isPreviousSession)
    allPreviousSession() {
      const list = this.currentStocks
      return list.length > 0 && list.every(s => s.previousSession)
    },
    visibleStocks() {
      const list = this.currentStocks
      return this.previewCount > 0 && !this.expanded ? list.slice(0, this.previewCount) : list
    },
    hiddenCount() {
      return this.currentStocks.length - this.visibleStocks.length
    },
    latestSnapshotLabel() {
      const times = this.currentStocks.map(s => this.snapshotLabel(s)).filter(Boolean).sort()
      return times.length ? times[times.length - 1] : '마지막 수집'
    }
  },
  watch: {
    active: {
      immediate: true,
      handler(v) {
        if (v) {
          this.fetchSurge()
          this.startAutoRefresh()
        } else {
          this.stopAutoRefresh()
        }
      }
    }
  },
  beforeUnmount() {
    this.stopAutoRefresh()
  },
  methods: {
    isMarketOpen() {
      const now = new Date()
      const day = now.getDay()
      if (day === 0 || day === 6) return false
      const mins = now.getHours() * 60 + now.getMinutes()
      return mins >= 540 && mins <= 930
    },
    async fetchSurge() {
      if (this.loading) return
      this.loading = true
      try {
        const res = await investorAPI.getAllSurgeStocks(this.minChange)
        const body = res?.data || res
        if (body?.success) {
          this.allStocks = body.data || {}
          this.lastUpdate = new Date().toLocaleTimeString('ko-KR')
        }
      } catch (e) {
        console.warn('[LiveSurge] 로딩 실패', e?.message)
      } finally {
        this.loading = false
      }
    },
    // 타이머는 카드가 보이는 동안 장 밖에서도 살려 두고, 갱신할지는 주기마다 판단한다(2026-12-10).
    // 예전엔 '여는 순간 장이 열려 있을 때만' 타이머를 만들었다 — 이 카드는 08:00 부터 보이는데(active 는 그 뒤로 바뀌지 않는다)
    // 08시대에 열어 둔 화면은 09:00 을 넘겨도 갱신이 시작되지 않아, 하루 종일 직전 거래일 목록과 '장중 수집 전' 안내가 남았다.
    startAutoRefresh() {
      this.stopAutoRefresh()
      this.isAutoRefresh = this.isMarketOpen()
      this.nextRefresh = 30
      this._countdownTimer = setInterval(() => {
        if (!this.isAutoRefresh) return
        this.nextRefresh--
        if (this.nextRefresh <= 0) this.nextRefresh = 30
      }, 1000)
      this._autoTimer = setInterval(async () => {
        if (!this.isMarketOpen()) {
          this.isAutoRefresh = false
          return
        }
        this.isAutoRefresh = true
        await this.fetchSurge()
        this.nextRefresh = 30
      }, REFRESH_MS)
    },
    stopAutoRefresh() {
      if (this._autoTimer) { clearInterval(this._autoTimer); this._autoTimer = null }
      if (this._countdownTimer) { clearInterval(this._countdownTimer); this._countdownTimer = null }
      this.isAutoRefresh = false
    },
    goStock(code) {
      if (code) this.$router.push(`/stock/${code}`)
    },
    // 카드는 버튼이라 안의 글자가 하나의 이름으로 읽힌다 — 핵심만 짧게(종목·순매수·등락률·지연 여부)
    cardLabel(stock) {
      const parts = [stock.stockName || stock.stockCode]
      if (stock.formattedNetBuyAmount) parts.push(`순매수 ${stock.formattedNetBuyAmount}`)
      if (stock.changeRate != null) parts.push(`등락률 ${this.formatRate(stock.changeRate)}`)
      if (stock.outdated) parts.push('갱신 지연')
      return `${parts.join(', ')} — 상세 보기`
    },
    shouldShowHotBadge(stock) {
      if (!stock.surgeLevel || stock.surgeLevel === 'NORMAL') return false
      if (stock.trendStatus === 'PROFIT_TAKING') return false
      return (stock.amountChange && Number(stock.amountChange) > 0) || stock.trendStatus === 'ACCUMULATING'
    },
    getSurgeLevelText(level) {
      if (level === 'HOT') return '🔥 HOT'
      if (level === 'WARM') return '⚡ WARM'
      return ''
    },
    getTrendClass(status) {
      if (status === 'ACCUMULATING') return 'trend-accumulating'
      if (status === 'PROFIT_TAKING') return 'trend-profit-taking'
      return 'trend-normal'
    },
    getTrendIcon(status) {
      if (status === 'ACCUMULATING') return '🚀'
      if (status === 'PROFIT_TAKING') return '💰'
      return ''
    },
    formatRankChange(change) {
      if (!change) return ''
      if (change > 0) return `▲${change}`
      if (change < 0) return `▼${Math.abs(change)}`
      return '-'
    },
    getRankChangeClass(change) {
      if (!change) return ''
      return change > 0 ? 'rank-up' : change < 0 ? 'rank-down' : ''
    },
    hasFormattedChange(val) { return val && val !== '-' },
    /** 가격·등락률이 실시간이 아니면 그 시점 — '(11/09 19:50)'. 실시간이거나 시각을 모르면 빈 문자열. */
    priceAsOfSuffix(stock) {
      if (!stock || stock.priceRealtime) return ''
      const s = this.snapshotLabel(stock)
      return s ? `(${s})` : ''
    },
    netBuyDateSuffix(stock) {
      const d = stock && stock.previousSession && typeof stock.snapshotDate === 'string' ? stock.snapshotDate.split('-') : null
      return d && d.length === 3 ? `(${d[1]}/${d[2]})` : ''
    },
    snapshotLabel(stock) {
      const t = stock && stock.snapshotTime
      if (!t || typeof t !== 'string') return ''
      const [h, m] = t.split(':')
      if (!h || !m) return ''
      // 직전 거래일 값이면 날짜를 붙인다 — 시각만 보이면 오늘 값처럼 읽힌다
      const d = stock.previousSession && typeof stock.snapshotDate === 'string' ? stock.snapshotDate.split('-') : null
      return d && d.length === 3 ? `${d[1]}/${d[2]} ${h}:${m}` : `${h}:${m}`
    },
    formatNumber(value) {
      if (!value) return '0'
      return Number(value).toLocaleString('ko-KR', { maximumFractionDigits: 2 })
    },
    formatRate(value) {
      if (!value) return '0.00%'
      const sign = value > 0 ? '+' : ''
      return `${sign}${Number(value).toFixed(2)}%`
    },
    getRateClass(value) {
      if (!value) return ''
      return Number(value) > 0 ? 'positive' : Number(value) < 0 ? 'negative' : ''
    },
    getAmountClass(value) {
      if (!value) return ''
      return Number(value) > 0 ? 'positive' : Number(value) < 0 ? 'negative' : ''
    }
  }
}
</script>

<style scoped>
.cadence {
  margin-left: 6px;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-secondary, rgba(255, 255, 255, 0.6));
}

.section-card {
  background: rgba(255,255,255,0.05);
  border: 1px solid rgba(255,255,255,0.1);
  border-radius: 20px;
  padding: 18px 20px;
  color: #fff;
}
.live-surge { background: linear-gradient(135deg, rgba(245,158,11,0.06), rgba(239,68,68,0.04)); }

.section-title-row {
  display: flex; align-items: center; justify-content: space-between;
  margin-bottom: 12px;
}
.section-title-row h2 {
  font-size: 17px; margin: 0; display: flex; align-items: center; gap: 8px;
}
.meta { display: flex; align-items: center; gap: 8px; }

.auto-refresh-badge {
  display: inline-flex; align-items: center; gap: 5px;
  padding: 3px 9px;
  border-radius: 10px;
  font-size: 11px; font-weight: 600;
  background: rgba(255,255,255,0.05);
  color: rgba(255,255,255,0.6);
}
.auto-refresh-badge .status-dot {
  width: 6px; height: 6px; border-radius: 50%;
  background: rgba(255,255,255,0.3);
}
.auto-refresh-badge.active {
  background: rgba(34,197,94,0.18);
  color: #4ade80;
}
.auto-refresh-badge.active .status-dot {
  background: #4ade80;
  animation: pulse 2s infinite;
}
.auto-refresh-badge .inactive-text { font-size: 11px; }
@keyframes pulse {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.4; }
}

.refresh-btn {
  background: rgba(255,255,255,0.08);
  border: 1px solid rgba(255,255,255,0.15);
  color: rgba(255,255,255,0.7);
  width: 28px; height: 28px;   /* WCAG 2.5.8 최소 타겟 24px — 22px 였음(2026-09-21 점검) */
  border-radius: 6px;
  cursor: pointer;
  font-size: 13px;
  display: inline-flex; align-items: center; justify-content: center;
  padding: 0;
}
.refresh-btn:hover:not(:disabled) {
  background: rgba(255,255,255,0.14);
  color: #fff;
}
.refresh-btn:disabled { opacity: 0.5; cursor: wait; }

/* 결측 — 자리는 지키되 실제 값과 구분되게 흐리게(§4c: 0 이나 빈칸으로 위장하지 않는다) */
.stock-details .value.missing { color: var(--text-light, #55557a); }

.sub-controls {
  display: flex; align-items: center; justify-content: space-between;
  flex-wrap: wrap; gap: 10px;
  margin-bottom: 12px;
}
.filter-item {
  display: flex; align-items: center; gap: 8px;
  font-size: 12px; color: rgba(255,255,255,0.6);
  white-space: nowrap;
}
.filter-item select {
  padding: 5px 10px;
  background: rgba(255,255,255,0.06);
  border: 1px solid rgba(255,255,255,0.12);
  color: #fff;
  border-radius: 7px;
  font-size: 12px;
}
.last-update {
  font-size: 11px; color: rgba(255,255,255,0.6);
}

.investor-tabs {
  display: flex; gap: 6px;
  background: rgba(0,0,0,0.18);
  padding: 4px;
  border-radius: 10px;
  margin-bottom: 12px;
}
.tab-btn {
  flex: 1;
  padding: 6px 12px;
  background: transparent;
  border: none;
  color: rgba(255,255,255,0.55);
  font-size: 12.5px;
  font-weight: 600;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.15s;
}
.tab-btn:hover { color: rgba(255,255,255,0.85); }
.tab-btn.active { background: rgba(255,255,255,0.08); color: #fff; }

.loading-state { display: flex; flex-direction: column; gap: 8px; }
.skel-row {
  height: 80px; border-radius: 12px;
  background: rgba(255,255,255,0.04);
  animation: skel 1.5s infinite;
}
@keyframes skel {
  0%, 100% { opacity: 0.5; }
  50% { opacity: 0.2; }
}

.stocks-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(260px, 100%), 1fr));
  gap: 12px;
}
.stock-card {
  position: relative;
  background: rgba(255,255,255,0.04);
  border: 1px solid rgba(255,255,255,0.08);
  border-radius: 12px;
  padding: 14px;
  cursor: pointer;
  transition: all 0.18s;
}
.stock-card:hover {
  background: rgba(255,255,255,0.07);
  transform: translateY(-1px);
}
/* 갱신 지연 — 글자를 흐리게 하지 않는다(대비 유지). 테두리 모양 + '갱신 지연' 글자로 구분 */
.stock-card.outdated { border-style: dashed; }
.stale-tag { font-size: 11px; font-weight: 600; color: #fbbf24; }
.surge-more {
  display: block; width: 100%; margin-top: 12px; min-height: 40px; padding: 8px 12px;
  border-radius: 10px; cursor: pointer; font-size: 13px; font-weight: 600;
  color: rgba(255,255,255,0.85); background: rgba(255,255,255,0.05); border: 1px solid rgba(255,255,255,0.14);
}
.surge-more:hover { background: rgba(255,255,255,0.09); }
.surge-stale-note {
  margin: 0 0 12px; padding: 8px 12px; border-radius: 8px; font-size: 12px; line-height: 1.5;
  color: #fbbf24; background: rgba(245, 158, 11, 0.12); border: 1px solid rgba(245, 158, 11, 0.35);
}
.surge-card.hot { border-color: rgba(239,68,68,0.4); background: rgba(239,68,68,0.06); }
.surge-card.warm { border-color: rgba(245,158,11,0.4); background: rgba(245,158,11,0.05); }
.surge-card.common { border-color: rgba(168,85,247,0.4); background: rgba(168,85,247,0.06); }
.surge-card.trend-accumulating { box-shadow: 0 0 0 1px rgba(34,197,94,0.25) inset; }
.surge-card.trend-profit-taking { box-shadow: 0 0 0 1px rgba(59,130,246,0.25) inset; }

.surge-badge-label {
  position: absolute; top: -8px; left: 12px;
  padding: 2px 8px;
  border-radius: 8px;
  font-size: 11px; font-weight: 700;
  background: var(--surface-solid, #1a1a2e);
}
.surge-badge-label.hot { color: #f87171; border: 1px solid rgba(239,68,68,0.5); }
.surge-badge-label.warm { color: #fbbf24; border: 1px solid rgba(245,158,11,0.5); }

.trend-badge {
  position: absolute; top: -8px; right: 12px;
  padding: 2px 8px;
  border-radius: 8px;
  font-size: 11px; font-weight: 700;
  background: var(--surface-solid, #1a1a2e);
}
.trend-badge.trend-accumulating { color: #4ade80; border: 1px solid rgba(34,197,94,0.5); }
.trend-badge.trend-profit-taking { color: #60a5fa; border: 1px solid rgba(59,130,246,0.5); }

.stock-header {
  display: flex; align-items: flex-start; justify-content: space-between;
  margin-bottom: 10px;
}
.stock-info { display: flex; flex-direction: column; gap: 2px; min-width: 0; flex: 1; }
.card-stock-name {
  font-size: 14px; font-weight: 600; color: #fff;
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
}
.card-stock-code {
  font-variant-numeric: tabular-nums; font-size: 11px;
  color: rgba(255,255,255,0.6);
}
.rank-info {
  display: flex; flex-direction: column; align-items: flex-end; gap: 2px;
  flex-shrink: 0;
}
.current-rank {
  font-size: 13px; font-weight: 700;
  color: rgba(255,255,255,0.7);
}
.rank-change-badge {
  font-size: 11px; font-weight: 700;
  padding: 1px 5px; border-radius: 5px;
  background: rgba(255,255,255,0.06);
  color: rgba(255,255,255,0.5);
}
.rank-change-badge.rank-up { background: rgba(239,68,68,0.18); color: #f87171; }
.rank-change-badge.rank-down { background: rgba(59,130,246,0.18); color: #60a5fa; }

.stock-details { display: flex; flex-direction: column; gap: 4px; }
.detail-row {
  display: flex; align-items: center; justify-content: space-between;
  font-size: 12px;
}
.detail-row .label { color: rgba(255,255,255,0.5); }
.detail-row .value { color: rgba(255,255,255,0.9); font-weight: 600; }
.detail-row.highlight .value { font-size: 13.5px; }
.detail-row .value.positive { color: #f87171; }
.detail-row .value.negative { color: #60a5fa; }
.foreign-row .label, .institution-row .label { font-size: 11.5px; }
.value.rate.positive { color: #f87171; }
.value.rate.negative { color: #60a5fa; }

.empty-msg {
  text-align: center; padding: 24px;
  color: rgba(255,255,255,0.6); font-size: 12.5px;
}
.empty-msg .hint { margin-top: 6px; font-size: 11px; opacity: 0.8; }

@media (max-width: 600px) {
  .section-card { padding: 14px 12px; }
  .section-title-row { align-items: flex-start; gap: 8px; }
  .section-title-row h2 { font-size: 15px; flex-wrap: wrap; gap: 0 6px; }
  .section-title-row h2 .cadence { flex-basis: 100%; margin-left: 0; }
  .meta { flex-shrink: 0; }
  .auto-refresh-badge { white-space: nowrap; }   /* '자동 / 갱신 / (24s)' 세 줄로 쪼개졌다 */
  /* 1fr 의 자동 최소값은 min-content 라 카드가 셀보다 넓어져 화면을 넘는다
     (2026-09-21 실측 315px 에서 셀 234px · 카드 290px). minmax(0,1fr) 로 최소값을 0 으로 내린다. */
  .stocks-grid { grid-template-columns: minmax(0, 1fr); }
  /* 카드 한 장이 205px 라 여섯 장이 1,200px 였다(2026-12-28) — 배지·이름·순위를 한 줄에, 값 넷은 두 줄에 둘씩 */
  .stock-card { display: flex; flex-wrap: wrap; align-items: center; padding: 10px 12px; }
  .surge-badge-label, .trend-badge { margin: 0 6px 0 0; }
  .stock-header { flex: 1 1 170px; align-items: center; margin-bottom: 0; }
  .stock-info { flex-direction: row; flex-wrap: wrap; align-items: baseline; gap: 0 6px; }
  .rank-info { flex-direction: row; align-items: center; gap: 6px; }
  .stock-details {
    flex: 1 1 100%; margin-top: 6px;
    display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 3px 16px;
  }
  .card-stock-name { font-size: 13px; }
  .detail-row { font-size: 11.5px; flex-wrap: wrap; }
}
</style>
