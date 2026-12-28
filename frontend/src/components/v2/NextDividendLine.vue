<template>
  <!-- 다음 현금배당(2026-12-29, 표시 전용) — 금액이 정해졌고 아직 살 수 있을 때만 한 줄. 모르거나 조회하지 못하면 아무 말도 하지 않는다
       ('배당 없음'이라는 뜻이 아니다). -->
  <p v-if="line" class="next-dividend"><b>{{ line }}</b><small>{{ EX_DIVIDEND_NOTE }}</small></p>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import apiClient from '../../utils/api'
import { dividendDeadlineLine, EX_DIVIDEND_NOTE } from '../../utils/marketDataLabels'

const props = defineProps({ stockCode: { type: String, required: true } })

const upcoming = ref(null)
let reqSeq = 0   // 종목을 바꾸면 늦게 온 이전 종목 응답을 버린다

const line = computed(() => dividendDeadlineLine(upcoming.value))

watch(() => props.stockCode, async (code) => {
  upcoming.value = null
  if (!code) return
  const seq = ++reqSeq
  try {
    const { data } = await apiClient.get(`/stock/${code}/dividend`)
    if (seq === reqSeq) upcoming.value = data?.data ?? null
  } catch (e) {
    // 모르면 말하지 않는다
  }
}, { immediate: true })
</script>

<style scoped>
.next-dividend { margin: 12px 0 0; font-size: 0.8125rem; line-height: 1.5; color: #6ee7b7; }
.next-dividend b { font-weight: 600; }
.next-dividend small { display: block; font-size: 0.75rem; color: var(--text-muted, #7878a0); }
</style>
