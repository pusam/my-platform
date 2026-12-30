<!-- 표 머리의 정렬 화살표. 2026-12-30: template 문자열이라 운영 화면에 그려지지 않았다(ScoreRing 과 같은 까닭). -->
<template>
  <span class="sort-arrow" :class="{ active }" aria-hidden="true">{{ active ? (dir === 'asc' ? '▲' : '▼') : '▽' }}</span>
</template>

<script>
export default {
  name: 'SortArrow',
  props: { active: Boolean, dir: { type: String, default: 'asc' } }
}
</script>

<style scoped>
.sort-arrow {
  font-size: 11px;
  color: #D1D5DB;
  margin-left: 2px;
}
.sort-arrow.active { color: #7C3AED; }
</style>
