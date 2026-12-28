<template>
  <!-- 최근 다섯 분기 실적(2026-12-29, 표시 전용) — 발굴 카드에서 '7~9월 영업이익 1년 전보다 -51%'를 보고 눌러 들어오면 그 앞뒤 분기가 여기 있다.
       조회 실패는 '실적 없음'과 구분하고, 분기 실적이 없는 종목(ETF 등)은 아무것도 그리지 않는다. -->
  <div v-if="failed || rows.length" class="quarter-history">
    <div class="qh-head">
      <span class="qh-title">분기 실적<small>(억 원)</small></span>
      <QuarterResultLine v-if="history && history.latest" class="qh-line" :stock-code="stockCode" :quarters="headline" />
    </div>
    <p v-if="failed" class="qh-note">불러오지 못했습니다</p>
    <template v-else>
      <table class="qh-table">
        <thead>
          <tr><th scope="col">기간</th><th scope="col">매출</th><th scope="col">영업이익</th><th scope="col">순이익</th></tr>
        </thead>
        <tbody>
          <tr v-for="r in rows" :key="r.key">
            <th scope="row">{{ r.period }}<small v-if="r.early">{{ r.early }}</small></th>
            <td v-for="(c, i) in r.cells" :key="i" :class="c.sign">{{ c.text }}</td>
          </tr>
        </tbody>
      </table>
      <p class="qh-note">{{ note }}</p>
    </template>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import apiClient from '../../utils/api'
import { quarterHistoryNote, quarterHistoryRows } from '../../utils/marketDataLabels'
import QuarterResultLine from './QuarterResultLine.vue'

const props = defineProps({ stockCode: { type: String, required: true } })

const history = ref(null)
const failed = ref(false)
let reqSeq = 0   // 종목을 바꾸면 늦게 온 이전 종목 응답을 버린다

const rows = computed(() => quarterHistoryRows(history.value))
const note = computed(() => quarterHistoryNote(history.value))
const headline = computed(() => ({ byCode: { [props.stockCode]: history.value?.latest } }))

watch(() => props.stockCode, async (code) => {
  history.value = null
  failed.value = false
  if (!code) return
  const seq = ++reqSeq
  try {
    const { data } = await apiClient.get(`/stock/${code}/quarters`)
    if (seq !== reqSeq) return
    failed.value = !data?.success || data.data?.available === false
    if (!failed.value) history.value = data.data
  } catch (e) {
    if (seq === reqSeq) failed.value = true
  }
}, { immediate: true })
</script>

<style scoped>
.quarter-history { margin-top: 14px; }
.qh-head { display: flex; flex-wrap: wrap; align-items: baseline; gap: 2px 10px; margin-bottom: 6px; }
.qh-title { font-size: 0.875rem; font-weight: 600; }
.qh-title small { margin-left: 4px; font-size: 0.75rem; font-weight: 400; color: var(--text-muted, #7878a0); }
.qh-line { font-size: 0.8125rem; color: var(--text-secondary, #b0b0c8); }
.qh-table { width: 100%; border-collapse: collapse; font-size: 0.8125rem; font-variant-numeric: tabular-nums; }
.qh-table th, .qh-table td { padding: 6px 4px; text-align: right; white-space: nowrap; border-bottom: 1px solid rgba(255, 255, 255, 0.06); }
.qh-table th { font-weight: 400; color: var(--text-muted, #7878a0); }
.qh-table th:first-child { text-align: left; }
.qh-table tbody tr:first-child td { font-weight: 600; }
.qh-table th small { display: block; font-size: 0.6875rem; color: #fbbf24; }
.qh-table td.negative { color: var(--stock-down, #60a5fa); }
.qh-note { margin: 6px 0 0; font-size: 0.75rem; line-height: 1.5; color: var(--text-muted, #7878a0); }
</style>
