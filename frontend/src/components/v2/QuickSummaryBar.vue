<template>
  <!-- 핵심 요약 카드 (항상 고정) — StockDetailDashboard 에서 분리 (P2-10) -->
  <div v-if="hasData && !loading" class="quick-summary-bar">
    <div class="qs-item" :title="basisTitle">
      <span class="qs-label">RSI</span>
      <span class="qs-value" :class="getQsRsiClass()">
        {{ diagnosisData?.technicalAnalysis?.rsi14 != null ? Number(diagnosisData.technicalAnalysis.rsi14).toFixed(0) : '-' }}
      </span>
      <span class="qs-badge" :class="getQsRsiClass()">
        {{ getQsRsiLabel() }}
      </span>
    </div>
    <div class="qs-item" :title="basisTitle">
      <span class="qs-label">20일선</span>
      <span class="qs-value" :class="getQsMaClass()">
        {{ getQsMaPosition() }}
      </span>
      <span class="qs-sub">{{ getQsMaDisparity() }}</span>
      <!-- 기준 종가(2026-10-07) — 확정 봉까지라 차트 해설(오늘 시세 기준)과 다를 수 있다 -->
      <span v-if="basisLabel" class="qs-basis">{{ basisLabel }}</span>
    </div>
    <div class="qs-item">
      <!-- 기간을 라벨에 박는다(2026-08-28) — 본문의 '당일' 수급 바와 이름이 같으면 다른 값이 틀려 보인다 -->
      <span class="qs-label" :title="SUPPLY_SCOPE_HINT">외국인 5일</span>
      <span class="qs-value" :class="getQsForeignClass()">
        {{ getQsForeignLabel() }}
      </span>
      <span class="qs-sub">{{ getQsForeignAmount() }}</span>
      <span v-if="getQsForeignStreak()" class="qs-streak">{{ getQsForeignStreak() }}</span>
    </div>
    <div class="qs-item">
      <span class="qs-label" :title="SUPPLY_SCOPE_HINT">기관 5일</span>
      <span class="qs-value" :class="getQsInstClass()">
        {{ getQsInstLabel() }}
      </span>
      <span class="qs-sub">{{ getQsInstAmount() }}</span>
      <span v-if="getQsInstStreak()" class="qs-streak">{{ getQsInstStreak() }}</span>
    </div>
    <!-- 리스크 = 리스크 점검(공시·재무 위험, 아래 리스크 카드와 같은 값) — 진단 종합점수가 아니다(2026-10-19) -->
    <div class="qs-item" title="공시·재무 위험 점검 결과 — 아래 리스크 카드와 같은 값">
      <span class="qs-label">리스크</span>
      <span class="qs-badge" :class="getQsRiskClass()">
        {{ getQsRiskLabel() }}
      </span>
    </div>
    <div class="qs-item">
      <!-- 점수는 없다 — 서버는 AI 총점을 보내지 않아 늘 '-' 였다(2026-12-28) -->
      <span class="qs-label">AI 의견</span>
      <span class="qs-badge" :class="'qs-rec-' + (aiAnalysis?.recommendation || 'hold').toLowerCase()">
        {{ aiOpinionLabel(aiAnalysis?.recommendation) }}
      </span>
    </div>
  </div>
  <div v-else-if="loading" class="quick-summary-bar skeleton">
    <div class="qs-item qs-skeleton" v-for="i in 6" :key="i"><div class="qs-skeleton-bar"></div></div>
  </div>
  <!-- 거래량 배수 — 차트가 받은 KRX 일봉끼리(utils/relativeVolume). 모르면 줄이 없다. -->
  <div v-if="hasData && !loading && volumeLabel" class="qs-volume-line">
    📊 {{ volumeLabel.when }} 거래량 <b>20일 평균의 {{ volumeLabel.times }}</b>
    <span class="qs-volume-note">KRX 기준 · 참고</span>
  </div>
</template>

<script setup>
import { computed } from 'vue';
import { aiOpinionLabel } from '../../utils/aiOpinion';
import { relativeVolumeLabel } from '../../utils/relativeVolume';
import { closeBasisLabel, closeBasisTitle, todayKstIso } from '../../utils/stockFormat';
/**
 * 5일 수급의 뜻 — 툴팁으로만(라벨에 다 쓰면 칸이 넘친다). 서버 StockAnalysisService.supplyRows 와 같은 말이어야 한다:
 * 확정치 표(investor_stock_daily)에 있는 종목은 최근 5거래일 전부, 없는 종목만 순위에 든 날(2026-11-06 부터. 설명은 12-28 에 고침).
 */
const SUPPLY_SCOPE_HINT =
  '최근 5거래일 순매수의 합 — 장 마감 뒤 종목별 확정치. 확정치를 받지 않는 종목은 순매수·순매도 순위에 든 날만 더합니다';

const props = defineProps({
  hasData: { type: Boolean, default: false },
  loading: { type: Boolean, default: false },
  diagnosisData: { type: Object, default: null },
  aiAnalysis: { type: Object, default: null },
  volumeRatio: { type: Object, default: null },   // utils/relativeVolume 결과 — { ratio, date }
  riskInfo: { type: Object, default: null }   // 리스크 점검(heavy) — 리스크 칸의 단일 출처
});

// RSI·20일선은 마감이 확정된 봉까지로 계산한다(장중엔 직전 거래일 종가) — 기준을 칸에 적는다(2026-10-07)
const technical = computed(() => props.diagnosisData?.technicalAnalysis);
const basisLabel = computed(() => closeBasisLabel(technical.value?.basisDate, technical.value?.basisFinal));
const basisTitle = computed(() =>
  closeBasisTitle(technical.value?.basisDate, todayKstIso(), technical.value?.basisFinal));

const volumeLabel = computed(() => relativeVolumeLabel(props.volumeRatio, todayKstIso()));

// ===== 핵심 요약 카드 헬퍼 (StockDetailDashboard 에서 이동, 로직 동일) =====
const getQsRsiClass = () => {
  const rsi = props.diagnosisData?.technicalAnalysis?.rsi14;
  if (rsi == null) return '';
  if (rsi >= 70) return 'qs-danger';
  if (rsi <= 30) return 'qs-cold';
  return 'qs-neutral';
};
const getQsRsiLabel = () => {
  const rsi = props.diagnosisData?.technicalAnalysis?.rsi14;
  if (rsi == null) return '';
  if (rsi >= 70) return '과매수';
  if (rsi <= 30) return '과매도';
  return '중립';
};
const getQsMaClass = () => {
  const d = props.diagnosisData?.technicalAnalysis?.disparity20;
  if (d == null) return '';
  return d >= 0 ? 'qs-positive' : 'qs-negative';
};
const getQsMaPosition = () => {
  const d = props.diagnosisData?.technicalAnalysis?.disparity20;
  if (d == null) return '-';
  return d >= 0 ? '위' : '아래';
};
const getQsMaDisparity = () => {
  const d = props.diagnosisData?.technicalAnalysis?.disparity20;
  if (d == null) return '';
  return (d >= 0 ? '+' : '') + Number(d).toFixed(1) + '%';
};
// 5일 수급 — 모르면 '-'. 0 은 순매수가 아니고, 작은 종목은 5일 합이 1억이 안 돼 0자리로 반올림하면 '순매도 -0억'이 된다(2026-12-28)
const netClass = (v) => (v > 0 ? 'qs-positive' : v < 0 ? 'qs-negative' : '');
const netLabel = (v) => (v == null ? '-' : v > 0 ? '순매수' : v < 0 ? '순매도' : '보합');
const netAmount = (v) => {
  if (v == null) return '';
  const n = Number(v);
  const digits = Math.abs(n) >= 10 ? 0 : Math.abs(n) >= 1 ? 1 : 2;
  return n === 0 ? '0억' : `${n > 0 ? '+' : ''}${n.toFixed(digits)}억`;
};
const foreignNet = () => props.diagnosisData?.supplyDemand?.foreignNet5Days;
const instNet = () => props.diagnosisData?.supplyDemand?.institutionNet5Days;
const getQsForeignClass = () => netClass(foreignNet());
const getQsInstClass = () => netClass(instNet());
const getQsForeignLabel = () => netLabel(foreignNet());
const getQsForeignAmount = () => netAmount(foreignNet());
const getQsInstLabel = () => netLabel(instNet());
const getQsInstAmount = () => netAmount(instNet());
// 연속 순매수일 배지 — 2일 이상 연속일 때만 "N일 연속"(참고 톤, 산식 미편입). null/0/1 은 미표시.
const streakLabel = (v) => (v != null && Number(v) >= 2 ? `${Number(v)}일 연속` : '');
const getQsForeignStreak = () => streakLabel(props.diagnosisData?.supplyDemand?.foreignBuyStreak);
const getQsInstStreak = () => streakLabel(props.diagnosisData?.supplyDemand?.institutionBuyStreak);
// 리스크 칸은 리스크 점검 결과(riskInfo.riskStatus) 그대로(2026-10-19). 예전엔 펀더멘털 진단 종합점수(≥70 SAFE)로 만들어,
// 아래 리스크 카드가 '위험 — 매수 주의'인데 요약 줄은 SAFE 일 수 있었다. 아직 못 받았으면 '-'(짐작하지 않는다), 공시를 확인하지
// 못했으면(UNKNOWN) '확인 불가'(2026-12-30 — 예전엔 서버가 이때도 SAFE 를 줘 '안전'이었다).
const RISK_STATUS = { SAFE: ['qs-safe', '안전'], WARNING: ['qs-warning', '주의'], DANGER: ['qs-danger', '위험'], UNKNOWN: ['qs-neutral', '확인 불가'] };
const getQsRiskClass = () => RISK_STATUS[props.riskInfo?.riskStatus]?.[0] ?? 'qs-neutral';
const getQsRiskLabel = () => RISK_STATUS[props.riskInfo?.riskStatus]?.[1] ?? '-';
</script>

<style scoped>
/* 핵심 요약 카드 */
.quick-summary-bar {
  display: grid;
  grid-template-columns: repeat(6, 1fr);
  gap: 8px;
  margin-bottom: 12px;
  padding: 12px;
  background: rgba(255,255,255,0.03);
  border: 1px solid rgba(255,255,255,0.08);
  border-radius: 12px;
}
.quick-summary-bar.skeleton { opacity: 0.5; }
.qs-item {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  padding: 6px 4px;
}
.qs-label { font-size: 11px; color: rgba(255,255,255,0.6); font-weight: 600; }
.qs-value { font-size: 16px; font-weight: 800; color: rgba(255,255,255,0.9); }
.qs-sub { font-size: 11px; color: rgba(255,255,255,0.6); }
.qs-basis { font-size: 11px; color: rgba(255,255,255,0.45); }
.qs-streak {
  font-size: 11px; font-weight: 700; margin-top: 1px;
  padding: 0 5px; border-radius: 4px;
  background: rgba(239,68,68,0.14); color: #f87171;
}
.qs-volume-line {
  margin-top: 8px; padding: 6px 12px; border-radius: 8px;
  font-size: 11.5px; color: #cbd5e1;
  background: rgba(148,163,184,0.10); border: 1px solid rgba(148,163,184,0.18);
}
.qs-volume-line b { color: #e2e8f0; font-variant-numeric: tabular-nums; }
.qs-volume-note { font-size: 11px; opacity: 0.6; margin-left: 6px; }
.qs-badge {
  font-size: 11px; font-weight: 700; padding: 1px 6px; border-radius: 4px;
  background: rgba(107,114,128,0.2); color: var(--text-muted, #9494bd);
}
/* 수급/이격도 등락 표시 — 행동 라벨(#ef4444 전용)이 아니라 등락 토큰을 쓴다(common.css 규약) */
.qs-positive { color: var(--stock-up, #f87171); }
.qs-negative { color: var(--stock-down, #60a5fa); }
.qs-neutral { color: rgba(255,255,255,0.7); }
.qs-danger { color: #ef4444; }
.qs-danger.qs-badge { background: rgba(239,68,68,0.15); color: #ef4444; }
.qs-cold { color: #3b82f6; }
.qs-cold.qs-badge { background: rgba(59,130,246,0.15); color: #3b82f6; }
.qs-safe { background: rgba(34,197,94,0.15); color: #22c55e; }
.qs-warning { background: rgba(245,158,11,0.15); color: #f59e0b; }
.qs-rec-buy { background: rgba(239,68,68,0.15); color: #ef4444; }
.qs-rec-trading_buy { background: rgba(239,68,68,0.1); color: #f87171; }
.qs-rec-hold { background: rgba(107,114,128,0.15); color: var(--text-muted, #9494bd); }
.qs-rec-sell { background: rgba(59,130,246,0.15); color: #3b82f6; }
.qs-rec-wait_and_buy { background: rgba(245,158,11,0.15); color: #f59e0b; }
.qs-skeleton { height: 50px; }
.qs-skeleton-bar {
  width: 60%; height: 14px; border-radius: 4px;
  background: rgba(255,255,255,0.08);
  animation: skeleton-pulse 1.5s infinite;
}
@keyframes skeleton-pulse { 0%,100% { opacity: 0.5; } 50% { opacity: 0.2; } }

@media (max-width: 768px) {
  .quick-summary-bar { grid-template-columns: repeat(3, minmax(0, 1fr)); }
  .qs-value { font-size: 14px; }
}
@media (max-width: 480px) {
  .quick-summary-bar { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px; padding: 10px; }
  .qs-value { font-size: 13px; }
  .qs-label { font-size: 11px; }
  .qs-sub { font-size: 11px; }
  .qs-badge { font-size: 11px; padding: 1px 5px; }
}
</style>
