<template>
  <!-- 목록 카드의 최근 분기 이익 한 줄(2026-12-28) — 사실만 보이고 판정하지 않는다. 모르면 줄이 없다 -->
  <span v-if="parts" class="quarter-result"><template v-for="(p, i) in parts" :key="i"><b v-if="p.sign" :class="p.sign">{{ p.text }}</b><template v-else>{{ p.text }}</template></template></span>
</template>

<script>
import { quarterResultParts } from '../../utils/marketDataLabels'

export default {
  name: 'QuarterResultLine',
  props: {
    stockCode: { type: String, default: '' },
    // 서버 응답의 quarter { available, byCode }
    quarters: { type: Object, default: null }
  },
  computed: {
    parts() {
      return quarterResultParts(this.stockCode, this.quarters)
    }
  }
}
</script>

<style scoped>
.quarter-result b { font-weight: 600; }
.quarter-result b.positive { color: var(--stock-up, #f87171); }
.quarter-result b.negative { color: var(--stock-down, #60a5fa); }
</style>
