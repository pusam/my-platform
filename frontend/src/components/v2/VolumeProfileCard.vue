<template>
  <!-- Volume Profile (가격대별 누적 거래량) — StockDetailDashboard 에서 분리 (P2-10) -->
  <section class="vp-section">
    <div class="vp-header">
      <span class="vp-header-icon">📊</span>
      <h3 class="vp-title">가격대별 거래량 (매물대)</h3>
      <InfoTooltip title="어느 가격에서 많이 거래됐나">
        <p>최근 {{ volumeProfile.periodDays }}거래일의 거래량을 가격대별로 나눠 쌓았습니다. 노란 막대가 가장 많이 거래된 가격,
          보라색 막대들이 전체 거래의 70%가 몰린 구간입니다.</p>
        <div class="tip-row">현재가가 이 구간보다 <b>아래</b> → 그동안 산 사람 대부분이 손해인 자리. <em>싸다는 뜻이 아닙니다</em></div>
        <div class="tip-row">현재가가 이 구간보다 <b>위</b> → 그동안 산 사람 대부분이 이익인 자리</div>
        <div class="tip-row">막대가 긴 가격에서는 오르내림이 자주 멈춥니다</div>
      </InfoTooltip>
      <span class="vp-stat">최다 거래 <strong>{{ priceAtTick(volumeProfile.poc) }}원</strong></span>
      <span class="vp-stat">70% 구간 {{ priceAtTick(volumeProfile.val) }} ~ {{ priceAtTick(volumeProfile.vah) }}원</span>
      <span class="vp-disclaimer">{{ volumeProfile.periodDays }}거래일 누적</span>
    </div>
    <div class="vp-grid">
      <!-- 가격 높은 순으로 위→아래 배치 -->
      <div v-for="(bin, i) in [...volumeProfile.bins].reverse()" :key="'vp'+i"
           class="vp-row"
           :class="{
             'vp-poc': isVpPoc(bin),
             'vp-in-va': isVpInValueArea(bin)
           }">
        <span class="vp-price">{{ priceAtTick((Number(bin.priceLow) + Number(bin.priceHigh)) / 2) }}</span>
        <div class="vp-bar-wrap">
          <div class="vp-bar" :style="{ width: vpBarWidth(bin) + '%' }"></div>
        </div>
        <span class="vp-pct">{{ bin.volumePct.toFixed(1) }}%</span>
      </div>
    </div>
  </section>
</template>

<script setup>
import { computed } from 'vue';
import InfoTooltip from '../InfoTooltip.vue';
import { priceAtTick } from '../../utils/stockFormat';

const props = defineProps({
  volumeProfile: { type: Object, required: true }
});

// ===== Volume Profile helpers (StockDetailDashboard 에서 이동, 로직 동일) =====
// bin 하나라도 volumePct 가 결측이면 Math.max → NaN → 전 막대 width:NaN% → 프로파일이 통째로
// 사라진다. 유한값만 사용하고, 개별 bin 결측은 0폭으로 축소(카드 전체 붕괴 방지).
const vpMaxPct = computed(() => {
  if (!props.volumeProfile?.bins) return 1;
  const pcts = props.volumeProfile.bins
    .map(b => Number(b.volumePct))
    .filter(Number.isFinite);
  return Math.max(...pcts, 1);
});
const vpBarWidth = (bin) => {
  const v = Number(bin.volumePct);
  return Number.isFinite(v) ? (v / vpMaxPct.value) * 100 : 0;
};
const isVpPoc = (bin) => {
  if (!props.volumeProfile) return false;
  const poc = Number(props.volumeProfile.poc);
  return poc >= Number(bin.priceLow) && poc < Number(bin.priceHigh);
};
const isVpInValueArea = (bin) => {
  if (!props.volumeProfile) return false;
  const vah = Number(props.volumeProfile.vah);
  const val = Number(props.volumeProfile.val);
  const mid = (Number(bin.priceLow) + Number(bin.priceHigh)) / 2;
  return mid >= val && mid <= vah;
};
</script>

<style scoped>
/* ========== Volume Profile 섹션 ========== */
.vp-section {
  background: rgba(255,255,255,0.03);
  border: 1px solid rgba(255,255,255,0.08);
  border-radius: 12px;
  padding: 14px 16px;
  margin-bottom: 12px;
}
.vp-header { display: flex; align-items: center; gap: 8px; margin-bottom: 10px; flex-wrap: wrap; }
.vp-header-icon { font-size: 18px; }
.vp-title { margin: 0; color: rgba(255,255,255,0.9); font-size: 15px; font-weight: 600; }
.vp-stat {
  font-size: 11px; color: rgba(255,255,255,0.65);
  padding: 3px 8px; background: rgba(255,255,255,0.06);
  border-radius: 10px;
  font-variant-numeric: tabular-nums;
}
.vp-stat strong { color: #fff; }
.vp-disclaimer {
  font-size: 11px; color: rgba(255,255,255,0.6);
  padding: 2px 8px; background: rgba(255,255,255,0.05); border-radius: 10px;
  margin-left: auto;
}
.vp-grid { display: flex; flex-direction: column; gap: 1px; }
.vp-row {
  display: grid;
  grid-template-columns: 60px 1fr 50px;
  align-items: center;
  gap: 8px;
  padding: 2px 4px;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  border-radius: 3px;
}
.vp-row.vp-in-va { background: rgba(99,102,241,0.06); }
.vp-row.vp-poc { background: rgba(234,179,8,0.15); }
.vp-price { color: rgba(255,255,255,0.7); text-align: right; }
.vp-row.vp-poc .vp-price { color: #facc15; font-weight: 700; }
.vp-bar-wrap { height: 10px; background: rgba(255,255,255,0.03); border-radius: 2px; overflow: hidden; }
.vp-bar {
  height: 100%;
  background: linear-gradient(90deg, rgba(99,102,241,0.4), rgba(99,102,241,0.7));
  border-radius: 2px;
  transition: width 0.3s;
}
.vp-row.vp-poc .vp-bar { background: linear-gradient(90deg, rgba(234,179,8,0.5), #facc15); }
.vp-pct { color: rgba(255,255,255,0.55); text-align: right; }
.vp-row.vp-poc .vp-pct { color: #facc15; font-weight: 700; }
</style>
