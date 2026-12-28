<!--
  투자자 동향 탭 — StockDetailDashboard 에서 분리 (P-IA 후속). 일별·장중 값은 한 줄에 하루(집계) 하나인 표다(2026-12-28).
  부모는 mainTab==='investor' 일 때만 마운트(v-else-if) + :key="stockCode" 로 종목 변경 시 새로 마운트.
  → 마운트 시 1회 fetch. (트레이딩지표 탭의 TradingIndicatorsPage 와 동일한 lazy-mount 패턴)
-->
<template>
  <div class="investor-tab-content">
    <div v-if="investorLoading" class="loading-overlay">
      <div class="loading-spinner"></div>
      <p>투자자 매매 동향 조회 중...</p>
    </div>

    <template v-else>
      <!-- 안내 문구 -->
      <div class="inv-info-banner">
        <span>💡</span>
        <span>{{ invDataNote }}</span>
      </div>

      <!-- 주가 vs 누적 순매수 추이 차트 -->
      <div v-if="invHasChartData" class="inv-section">
        <h2 class="inv-section-title">📊 주가 vs 누적 순매수 추이</h2>
        <div class="inv-period-selector">
          <button v-for="period in invChartPeriods" :key="period.value"
                  :class="['inv-period-btn', { active: invSelectedPeriod === period.value }]"
                  @click="invSelectedPeriod = period.value">
            {{ period.label }}
          </button>
        </div>
        <div class="inv-chart-wrapper">
          <Line :data="invChartData" :options="invChartOptions" />
        </div>
        <div class="inv-chart-legend">
          <span class="inv-legend-item"><span class="inv-legend-color" style="background:#888"></span>주가</span>
          <span v-for="inv in invShownInvestors" :key="inv.key" class="inv-legend-item">
            <span class="inv-legend-color" :style="{ background: inv.color }"></span>{{ inv.label }}
            <b>{{ eokCell(invFilteredChartData.at(-1)?.[inv.key]) }}억</b>
          </span>
        </div>
      </div>

      <!-- 장중 가집계 — 집계가 들어온 시각만(서버 InvestorSurgeService.getStockIntradayTrend) -->
      <div v-if="invHasSurgeData" class="inv-section">
        <h2 class="inv-section-title">📈 장중 수급 가집계 ({{ invSurgeDayLabel }})</h2>
        <div class="inv-investor-tabs">
          <button v-for="type in invSurgeTypes" :key="type.value"
                  :class="['inv-tab-btn', { active: invSelectedInvestor === type.value }]"
                  @click="invSelectedInvestor = type.value">
            {{ type.label }}
          </button>
        </div>
        <template v-if="invCurrentSurgeTrend.length > 0">
          <table class="inv-table inv-tally-table">
            <thead><tr><th>집계 시각</th><th>누적(억원)</th><th>새로 산 금액</th><th>그때 주가</th></tr></thead>
            <tbody>
              <tr v-for="(item, i) in invCurrentSurgeTrend" :key="item.snapshotTime">
                <th>{{ invFormatTime(item.snapshotTime) }}</th>
                <td :class="signClass(item.netBuyAmount)">{{ eokCell(item.netBuyAmount) }} <small>{{ item.currentRank }}위</small></td>
                <td v-if="i === 0"><small>첫 집계</small></td>
                <td v-else :class="signClass(item.amountChange)">{{ eokCell(item.amountChange) }}</td>
                <td>{{ formatPrice(item.currentPrice) }} <small :class="signClass(item.changeRate)">{{ signedPercentOrDash(item.changeRate) }}</small></td>
              </tr>
            </tbody>
          </table>
          <p class="inv-tally-note">가집계는 하루 네댓 번만 들어옵니다 — 그 사이 금액은 주가를 따라 움직일 뿐이라 뺐습니다. 순위(상위 30)에 든 시각만 있고, 장 마감 뒤 확정치와 다를 수 있습니다.</p>
        </template>
        <div v-else class="inv-no-data">선택한 투자자의 장중 데이터가 없습니다.</div>
      </div>

      <!-- 일별 순매수 -->
      <div v-if="invRecentDailyTrades.length > 0" class="inv-section">
        <h2 class="inv-section-title">📅 일별 순매수 (억원)</h2>
        <table class="inv-table inv-daily-table">
          <thead><tr><th>날짜</th><th>종가</th><th v-for="inv in INVESTORS" :key="inv.key">{{ inv.label }}</th></tr></thead>
          <tbody>
            <tr v-for="day in invRecentDailyTrades" :key="day.tradeDate">
              <th>{{ invFormatDate(day.tradeDate) }}</th>
              <td>{{ formatPrice(day.closePrice || day.foreign?.closePrice || day.institution?.closePrice) }}</td>
              <td v-for="inv in INVESTORS" :key="inv.key" :class="signClass(day[inv.key]?.netBuyAmount)">{{ eokCell(day[inv.key]?.netBuyAmount) }}</td>
            </tr>
          </tbody>
        </table>
        <button v-if="!invShowAllDays && invStockData.dailyTrades.length > DAYS_FIRST" type="button" class="inv-more-btn" @click="invShowAllDays = true">30일 보기</button>
        <p class="inv-tally-note">기관에는 연기금이 들어 있습니다.</p>
      </div>

      <div v-if="!invHasSurgeData && !invHasChartData && !investorLoading" class="inv-no-data">
        <p v-if="invLoadFailed">투자자 매매 데이터를 불러오지 못했습니다. <button type="button" class="inv-period-btn" @click="fetchInvestorData">다시 시도</button></p>
        <template v-else>
          <p>💡 해당 종목의 투자자 매매 데이터가 없습니다.</p>
          <p class="hint">추천 후보·저평가·주도주·관심·보유 종목은 저녁마다 받습니다. 열어 본 종목도 장이 끝난 뒤 저녁에 지난 30거래일치를 받습니다.</p>
        </template>
      </div>
    </template>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue';
import api from '../../utils/api';
import { eokCell } from '../../utils/stockFormat';
import { signClass, signedPercentOrDash } from '../../utils/marketDataLabels';
import { Line } from 'vue-chartjs';
import {
  Chart as ChartJS,
  CategoryScale, LinearScale, PointElement, LineElement, Title, Tooltip, Legend
} from 'chart.js';

ChartJS.register(CategoryScale, LinearScale, PointElement, LineElement, Title, Tooltip, Legend);

const props = defineProps({
  stockCode: { type: String, required: true }
});

// 상태
const investorLoading = ref(false);
const invStockData = ref(null);
const invSurgeTrend = ref({ FOREIGN: [], INSTITUTION: [] });
const invSelectedInvestor = ref('FOREIGN');
const invSelectedPeriod = ref(1);
const invShowAllDays = ref(false);
const invLoadFailed = ref(false);
const DAYS_FIRST = 10;

const INVESTORS = [
  { key: 'foreign', label: '외국인', color: '#e53e3e' },
  { key: 'institution', label: '기관', color: '#48bb78' },
  { key: 'pension', label: '연기금', color: '#9f7aea' }
];

// 연기금의 장중 가집계는 KIS 에 없다 — 늘 비어 있던 탭과 조회를 지웠다(2026-12-28)
const invSurgeTypes = [
  { value: 'FOREIGN', label: '외국인' },
  { value: 'INSTITUTION', label: '기관' }
];

// 달력으로 센다 — 거래일 30개를 '1개월'이라 하면 6주가 나온다(2026-12-28)
const invChartPeriods = [
  { value: 1, label: '1개월' },
  { value: 3, label: '3개월' },
  { value: 6, label: '6개월' }
];

// ========== 계산 속성 ==========
const invHasSurgeData = computed(() =>
  invSurgeTrend.value.FOREIGN.length > 0 ||
  invSurgeTrend.value.INSTITUTION.length > 0
);

const invCurrentSurgeTrend = computed(() =>
  invSurgeTrend.value[invSelectedInvestor.value] || []
);

// 오늘 스냅샷이 없으면 서버가 최근 거래일 값을 준다 — '오늘'이라 하면 어제 장중 기록이 오늘 일처럼 읽힌다(2026-11-06)
const invSurgeDayLabel = computed(() => {
  const t = invSurgeTrend.value;
  const item = invCurrentSurgeTrend.value[0] || t.FOREIGN[0] || t.INSTITUTION[0];
  if (!item?.previousSession || typeof item.snapshotDate !== 'string') return '오늘';
  const [, month, day] = item.snapshotDate.split('-');
  return `${month}/${day}`;
});

// 일별 값의 출처 — 확정치가 있는 날과 순위에 든 날만 있는 구간을 나눠 말한다(2026-11-06)
const invDataNote = computed(() => {
  const from = invStockData.value?.confirmedFrom;
  if (typeof from !== 'string') return '이 종목은 순위(하루 상위 30)에 든 날의 기록만 있습니다 — 누적이 실제와 다를 수 있습니다.';
  const [, month, day] = from.split('-');
  return `${month}/${day} 이후는 종목별 확정치입니다. 그 전은 순위(하루 상위 30)에 든 날의 기록만 있어 누적이 실제와 다를 수 있습니다.`;
});

const invHasChartData = computed(() =>
  invStockData.value?.dailyTrades?.length > 0
);

const invRecentDailyTrades = computed(() =>
  (invStockData.value?.dailyTrades || []).slice(0, invShowAllDays.value ? 30 : DAYS_FIRST)
);

/** 고른 기간의 날들(옛날 → 오늘)과 그 안에서의 누적(억) */
const invFilteredChartData = computed(() => {
  const sorted = [...(invStockData.value?.dailyTrades || [])]
    .sort((a, b) => new Date(a.tradeDate) - new Date(b.tradeDate));
  if (!sorted.length) return [];
  const from = new Date(sorted.at(-1).tradeDate);
  from.setUTCMonth(from.getUTCMonth() - invSelectedPeriod.value);
  const sum = { foreign: 0, institution: 0, pension: 0 };
  return sorted.filter(d => new Date(d.tradeDate) >= from).map(day => {
    for (const { key } of INVESTORS) sum[key] += Number(day[key]?.netBuyAmount || 0);
    return {
      ...sum,
      date: day.tradeDate,
      price: day.closePrice || day.foreign?.closePrice || day.institution?.closePrice
    };
  });
});

/** 값이 하나라도 있는 주체만 그린다 — 받은 적 없는 연기금이 '0억' 선으로 보이지 않게(§4c) */
const invShownInvestors = computed(() => INVESTORS.filter(({ key }) =>
  invStockData.value?.dailyTrades?.some(d => d[key]?.netBuyAmount != null)));

const invChartData = computed(() => {
  const data = invFilteredChartData.value;
  const line = (label, values, color, yAxisID) =>
    ({ label, data: values, borderColor: color, backgroundColor: color, yAxisID, tension: 0.1, pointRadius: data.length > 40 ? 0 : 2, borderWidth: 2 });
  return {
    labels: data.map(d => `${Number(d.date.slice(5, 7))}/${Number(d.date.slice(8, 10))}`),
    datasets: [
      line('주가', data.map(d => d.price), '#888', 'y-price'),
      ...invShownInvestors.value.map(({ key, label, color }) => line(label, data.map(d => d[key]), color, 'y-cumulative'))
    ]
  };
});

const invChartOptions = computed(() => ({
  responsive: true,
  maintainAspectRatio: false,
  interaction: { mode: 'index', intersect: false },
  plugins: {
    legend: { display: false },
    tooltip: {
      backgroundColor: 'rgba(15,15,35,0.95)',
      titleColor: '#fff', bodyColor: '#ccc',
      borderColor: '#4a4a8a', borderWidth: 1, padding: 12,
      callbacks: {
        label: (ctx) => {
          const label = ctx.dataset.label || '';
          const value = ctx.parsed.y;
          if (label === '주가') return `${label}: ${Number(value).toLocaleString()}원`;
          return `${label}: ${value.toFixed(2)}억`;
        }
      }
    }
  },
  scales: {
    x: { ticks: { color: '#888', maxTicksLimit: 15 }, grid: { color: 'rgba(255, 255, 255, 0.05)' } },
    'y-price': {
      type: 'linear', display: true, position: 'left',
      title: { display: true, text: '주가 (원)', color: '#888' },
      ticks: { color: '#888', callback: (v) => Number(v).toLocaleString() },
      grid: { color: 'rgba(255, 255, 255, 0.05)' }
    },
    'y-cumulative': {
      type: 'linear', display: true, position: 'right',
      title: { display: true, text: '누적 순매수 (억)', color: '#888' },
      ticks: { color: '#888', callback: (v) => v.toFixed(0) + '억' },
      grid: { drawOnChartArea: false }
    }
  }
}));

// ========== 데이터 조회 (마운트 시 1회) ==========
const fetchInvestorData = async () => {
  if (!props.stockCode) return;
  investorLoading.value = true;
  invLoadFailed.value = false;
  const surge = (investorType) => api.get(`/investor/surge/trend/${props.stockCode}`, { params: { investorType } })
    .then(r => (r.data.success ? r.data.data || [] : []))
    .catch(err => { console.error('장중 수급 집계 조회 오류:', err); return []; });   // 없어도 일별 표는 보인다
  try {
    const [daily, FOREIGN, INSTITUTION] = await Promise.all([
      api.get(`/investor/stock/${props.stockCode}`, { params: { days: 190 } })
        .then(r => (r.data.success ? r.data.data : null)),
      surge('FOREIGN'),
      surge('INSTITUTION')
    ]);
    invStockData.value = daily;
    invSurgeTrend.value = { FOREIGN, INSTITUTION };
    // 데이터 있는 탭으로 자동 전환
    if (!FOREIGN.length && INSTITUTION.length) invSelectedInvestor.value = 'INSTITUTION';
  } catch (err) {
    // 404 = 수집된 적 없는 종목. 그 밖은 실패다 — '없습니다'라 하지 않는다(§4c)
    invLoadFailed.value = err?.response?.status !== 404;
    if (invLoadFailed.value) console.error('투자자 데이터 조회 오류:', err);
  } finally {
    investorLoading.value = false;
  }
};

onMounted(fetchInvestorData);

// ========== 포맷터 ==========
const formatPrice = (price) => {
  if (!price) return '-';
  return Number(price).toLocaleString('ko-KR');
};

const invFormatTime = (timeStr) => {
  if (!timeStr) return '-';
  const parts = timeStr.split(':');
  return `${parts[0]}:${parts[1]}`;
};

const invFormatDate = (dateStr) =>
  `${dateStr.slice(5, 7)}/${dateStr.slice(8, 10)} ${['일','월','화','수','목','금','토'][new Date(dateStr).getUTCDay()]}`;
</script>

<style scoped>
/* 로딩 (부모와 동일 — 분리된 컴포넌트라 자체 정의) */
.loading-overlay {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 400px;
  color: var(--text-muted, #7878a0);
}

.loading-spinner {
  width: 50px;
  height: 50px;
  border: 4px solid #3a3a6a;
  border-top-color: var(--primary-start);
  border-radius: 50%;
  animation: spin 1s linear infinite;
  margin-bottom: 16px;
}

@keyframes spin { to { transform: rotate(360deg); } }

.investor-tab-content {
  max-width: 1200px;
  margin: 0 auto;
}

.inv-info-banner {
  display: flex;
  align-items: center;
  gap: 10px;
  background: rgba(30, 30, 60, 0.6);
  border: 1px solid rgba(74, 74, 138, 0.3);
  border-radius: 10px;
  padding: 12px 16px;
  margin-bottom: 20px;
  color: var(--text-secondary, #b0b0c8);
  font-size: 0.9rem;
}

.inv-section {
  margin-bottom: 24px;
}

.inv-section-title {
  color: #fff;
  font-size: 1.2rem;
  margin-bottom: 14px;
  padding-bottom: 8px;
  border-bottom: 2px solid rgba(255,255,255,0.1);
}

.inv-period-selector {
  display: flex;
  gap: 8px;
  margin-bottom: 16px;
}

.inv-period-btn {
  padding: 8px 16px;
  background: rgba(30, 30, 60, 0.6);
  border: 1px solid rgba(255,255,255,0.1);
  border-radius: 8px;
  color: var(--text-muted, #7878a0);
  cursor: pointer;
  font-size: 0.9rem;
  font-weight: 600;
  transition: all 0.3s;
}

.inv-period-btn.active {
  background: rgba(102,126,234,0.3);
  border-color: rgba(102,126,234,0.5);
  color: #fff;
}

.inv-chart-wrapper {
  background: rgba(30, 30, 60, 0.5);
  border-radius: 12px;
  padding: 16px;
  height: 350px;
  border: 1px solid rgba(255,255,255,0.08);
}

.inv-chart-legend {
  display: flex;
  justify-content: center;
  gap: 24px;
  margin-top: 12px;
}

.inv-legend-item {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--text-secondary, #b0b0c8);
  font-size: 0.85rem;
}

.inv-legend-color {
  width: 20px;
  height: 3px;
  border-radius: 2px;
}

.inv-investor-tabs {
  display: flex;
  gap: 10px;
  margin-bottom: 14px;
}

.inv-tab-btn {
  padding: 10px 20px;
  background: rgba(30, 30, 60, 0.6);
  border: 1px solid rgba(255,255,255,0.1);
  border-radius: 10px;
  color: var(--text-muted, #7878a0);
  cursor: pointer;
  font-size: 0.95rem;
  font-weight: 600;
  transition: all 0.3s;
}

.inv-tab-btn.active {
  background: rgba(229, 62, 62, 0.2);
  border-color: rgba(229, 62, 62, 0.4);
  color: #e53e3e;
}

.inv-tab-btn:hover:not(.active) {
  border-color: rgba(255,255,255,0.2);
  color: var(--text-secondary, #b0b0c8);
}

.inv-no-data {
  text-align: center;
  padding: 40px;
  color: var(--text-muted, #7878a0);
}

.inv-no-data .hint {
  font-size: 0.9rem;
  color: var(--text-secondary, #b0b0c8);
  margin-top: 8px;
}

/* 일별·장중 표 — 하루(집계) 한 줄 */
.inv-table {
  width: 100%;
  border-collapse: collapse;
  background: rgba(30, 30, 60, 0.5);
  border-radius: 12px;
  overflow: hidden;
  font-size: 0.875rem;
  font-variant-numeric: tabular-nums;
}
.inv-table th, .inv-table td {
  padding: 9px 10px;
  text-align: right;
  white-space: nowrap;
  border-bottom: 1px solid rgba(255, 255, 255, 0.06);
}
.inv-table th:first-child { text-align: left; }
.inv-table thead th { color: var(--text-muted, #7878a0); font-size: 0.75rem; font-weight: 600; }
.inv-table tbody th { color: var(--text-secondary, #b0b0c8); font-weight: 500; }
.inv-table td { color: #ddd; font-weight: 600; }
.inv-table small { color: var(--text-muted, #7878a0); font-size: 0.75rem; font-weight: 400; }
.inv-table .positive { color: var(--stock-up, #f87171); }
.inv-table .negative { color: var(--stock-down, #60a5fa); }
.inv-tally-note { margin: 8px 2px 0; color: var(--text-muted, #7878a0); font-size: 0.75rem; line-height: 1.5; }
.inv-more-btn {
  display: block;
  width: 100%;
  min-height: 40px;
  margin-top: 8px;
  border: 1px solid rgba(255, 255, 255, 0.1);
  border-radius: 8px;
  background: rgba(30, 30, 60, 0.6);
  color: var(--text-secondary, #b0b0c8);
  font-size: 0.875rem;
  cursor: pointer;
}

@media (max-width: 768px) {
  .inv-investor-tabs { flex-wrap: wrap; }
  .inv-tab-btn { flex: 1; min-width: 100px; text-align: center; }
  .inv-chart-wrapper { height: 260px; padding: 12px; }
  .inv-chart-legend { flex-wrap: wrap; gap: 6px 14px; }
  .inv-legend-item { font-size: 0.78rem; }
}

@media (max-width: 480px) {
  .inv-chart-wrapper { height: 220px; padding: 10px; }
  .inv-table { font-size: 0.8125rem; }
  .inv-table th, .inv-table td { padding: 8px 6px; }
}
</style>
