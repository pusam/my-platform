<!-- 점수 고리(마법의 공식 표). 2026-12-30: 표 파일 안에 template 문자열로 있을 땐 운영 화면에 그려지지 않았다(Vue 의 런타임 전용 빌드). -->
<template>
  <div class="score-ring" :style="{ width: size + 'px', height: size + 'px' }">
    <svg :width="size" :height="size" class="score-ring-svg" aria-hidden="true">
      <circle :cx="size / 2" :cy="size / 2" :r="r" fill="none" stroke-width="3.5" stroke="rgba(148,163,184,0.22)" />
      <circle :cx="size / 2" :cy="size / 2" :r="r" fill="none" stroke-width="3.5" stroke-linecap="round"
              :stroke="grade.ring" :stroke-dasharray="c" :stroke-dashoffset="offset" class="score-ring-progress" />
    </svg>
    <div class="score-ring-label">
      <span class="score-ring-grade" :style="{ color: grade.color }">{{ grade.grade }}</span>
      <span class="score-ring-num">{{ score }}</span>
    </div>
  </div>
</template>

<script>
export default {
  name: 'ScoreRing',
  props: {
    score: { type: Number, default: 0 },
    grade: { type: Object, required: true },
    size: { type: Number, default: 52 }
  },
  computed: {
    r() { return (this.size - 8) / 2 },
    c() { return 2 * Math.PI * this.r },
    offset() { return this.c - (this.score / 100) * this.c }
  }
}
</script>

<style scoped>
.score-ring {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.score-ring-svg {
  position: absolute;
  transform: rotate(-90deg);
}
.score-ring-progress {
  transition: stroke-dashoffset 0.7s ease-out;
}
.score-ring-label {
  display: flex;
  flex-direction: column;
  align-items: center;
  line-height: 1;
  z-index: 1;
}
.score-ring-grade {
  font-size: 11px;
  font-weight: 900;
  letter-spacing: 0.5px;
}
.score-ring-num {
  font-size: 11px;
  color: var(--text-muted, #9494bd);
  margin-top: 1px;
  font-variant-numeric: tabular-nums;
}
</style>
