<template>
  <!-- '이 목록대로 샀다면'(2026-12-28) — 서버가 잰 지난 성적을 사실만 보인다. 믿고 사도 된다는 판정이 아니라 좋다·나쁘다를 말하지 않는다 -->
  <details v-if="headline" class="list-perf">
    <summary>
      이 목록대로 샀다면 {{ headline.holdingDays }}거래일 뒤 평균
      <strong :class="signClass(headline.listPct)">{{ signedPctLabel(headline.listPct) }}</strong>
      · {{ peerLabel }} {{ signedPctLabel(headline.peerPct) }} · 코스피 {{ signedPctLabel(headline.kospiPct) }}
    </summary>
    <table>
      <thead>
        <tr><th scope="col">보유</th><th scope="col">이 목록</th><th scope="col">{{ peerLabel }}</th><th scope="col">코스피</th><th scope="col">앞선 날</th></tr>
      </thead>
      <tbody>
        <tr v-for="h in horizons" :key="h.holdingDays">
          <th scope="row">{{ h.holdingDays }}거래일</th>
          <template v-if="h.startDays > 0">
            <td :class="signClass(h.listPct)">{{ signedPctLabel(h.listPct) }}</td>
            <td>{{ signedPctLabel(h.peerPct) }}</td>
            <td>{{ signedPctLabel(h.kospiPct) }}</td>
            <td>{{ h.startDays }}일 중 {{ h.aheadDays }}일</td>
          </template>
          <td v-else colspan="4" class="list-perf-pending">{{ h.firstResultDay ? `${md(h.firstResultDay)}부터 나옵니다` : '아직 없습니다' }}</td>
        </tr>
      </tbody>
    </table>
    <p>
      {{ period }}에 나온 목록{{ headline.startDays > 1 ? ` ${headline.startDays}개를` : '을' }} 다음 거래일 종가에 똑같이 나눠 샀다고 친 평균입니다.
      기간이 서로 겹쳐 {{ headline.holdingDays }}거래일씩 따로 시험한 것은 {{ headline.separateTests }}번뿐이고,
      사고파는 비용(왕복 약 0.23%)은 빼지 않았습니다 — 참고만 하세요.{{ note ? ` ${note}` : '' }}
    </p>
  </details>
  <p v-else-if="waiting || unmeasured" class="list-perf-none">{{ waiting || unmeasured }}</p>
</template>

<script>
import { signedPctLabel, signClass } from '../../utils/marketDataLabels'

export default {
  name: 'ListPerformanceLine',
  props: {
    /** { through, horizons: [{ holdingDays, startDays, aheadDays, separateTests, listPct, peerPct, kospiPct, firstDay, lastDay, firstResultDay }] } — 없으면 null */
    performance: { type: Object, default: null },
    /** 견준 전체의 이름 — '전 종목' · '1조 원 이상 전체' */
    peerLabel: { type: String, required: true },
    /** 이 목록만의 단서 한 문장(선택) */
    note: { type: String, default: '' },
    /** 재지 않은 보기일 때 대신 할 말(선택) */
    unmeasured: { type: String, default: '' }
  },
  computed: {
    horizons() {
      return Array.isArray(this.performance?.horizons) ? this.performance.horizons : []
    },
    /** 결과가 있는 가장 짧은 기간. */
    headline() {
      return this.horizons.find(h => h.startDays > 0) || null
    },
    waiting() {
      const first = this.horizons.find(h => h.firstResultDay)
      return !this.headline && first ? `이 목록대로 샀을 때의 성적은 ${this.md(first.firstResultDay)}부터 나옵니다` : ''
    },
    period() {
      const { firstDay, lastDay } = this.headline
      return firstDay === lastDay ? this.md(firstDay) : `${this.md(firstDay)}~${this.md(lastDay)}`
    }
  },
  methods: {
    signedPctLabel,
    signClass,
    md(day) {
      return `${Number(String(day).slice(5, 7))}/${Number(String(day).slice(8, 10))}`
    }
  }
}
</script>

<style scoped>
.list-perf,
.list-perf-none {
  margin: 0 0 12px;
  font-size: 0.8rem;
  line-height: 1.5;
  color: rgba(255, 255, 255, 0.78);
  word-break: keep-all;
  overflow-wrap: break-word;
}
.list-perf-none { color: var(--text-muted, #8a95a3); }

.list-perf {
  padding: 0 10px;
  border-radius: 6px;
  background: rgba(255, 255, 255, 0.04);
}
.list-perf summary {
  padding: 9px 0;
  cursor: pointer;
}
.list-perf summary strong { font-weight: 700; }

.list-perf table {
  width: 100%;
  border-collapse: collapse;
  font-variant-numeric: tabular-nums;
}
.list-perf th,
.list-perf td {
  padding: 5px 4px;
  text-align: right;
  font-weight: 500;
  border: 0;   /* 전역 표 스타일이 줄 제목(th)에만 더 밝은 밑줄을 그어 첫 칸 아래에만 선이 보였다 */
  border-top: 1px solid rgba(255, 255, 255, 0.07);
}
.list-perf th:first-child { text-align: left; padding-left: 0; }
.list-perf thead th {
  font-size: 0.72rem;
  color: var(--text-muted, #8a95a3);
  border-top: 0;
}
.list-perf-pending { color: var(--text-muted, #8a95a3); }
.list-perf p {
  margin: 0;
  padding: 8px 0 10px;
  font-size: 0.75rem;
  color: var(--text-muted, #8a95a3);
}

.positive { color: var(--stock-up, #f87171); }
.negative { color: var(--stock-down, #60a5fa); }
</style>
