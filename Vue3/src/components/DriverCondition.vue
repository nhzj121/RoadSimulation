<template>
  <span v-if="current" class="driver-condition" :style="{ color: current.color, background: current.background }">
    <span v-if="resting" aria-hidden="true" class="sleep">Zzz</span>
    <span v-else class="dot" aria-hidden="true"></span>
    {{ previous && current.label === '休息中' ? '上次状态为休息' : current.label }}
    <span v-if="resting && left != null">剩余 {{ format(left) }}</span>
    <span v-else-if="resting && resumeTime"> · {{ resumeTime }} 恢复</span>
    <template v-if="resting && left != null">
      <span v-if="detailed" class="duration">已休息 {{ format(total - left) }} / 共 {{ format(total) }}</span>
      <progress :value="total - left" :max="total" aria-label="休息进度"></progress>
    </template>
  </span>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({ condition: Object, previous: Boolean, detailed: Boolean })
const total = computed(() => props.condition?.durationSeconds)
const left = computed(() => Number.isFinite(props.condition?.remainingSeconds) && total.value > 0
  ? Math.min(total.value, Math.max(0, props.condition.remainingSeconds)) : null)
const format = seconds => Math.floor(seconds / 60) + '分' + String(seconds % 60).padStart(2, '0') + '秒'
const conditions = {
  ENERGETIC: { label: '精力充沛', color: '#11633e', background: '#dcfce7' },
  NORMAL: { label: '正常驾驶', color: '#1d4d98', background: '#e0edff' },
  TIRED: { label: '疲惫驾驶', color: '#984108', background: '#ffedd5' },
  EXHAUSTED: { label: '过度疲劳', color: '#a11c27', background: '#fee2e2' },
  RESTING: { label: '休息中', color: '#6332a4', background: '#f0e6ff' }
}
const current = computed(() => conditions[props.condition?.state])
const resting = computed(() => !props.previous && props.condition?.state === 'RESTING')
// 仿真本地时间，避免浏览器时区换算。
const resumeTime = computed(() => props.condition?.restUntil?.match?.(/[T ](\d\d:\d\d)/)?.[1])
</script>

<style scoped>
.driver-condition {
  display: inline-flex; flex-wrap: wrap; align-items: center; gap: 5px; border-radius: 6px;
  padding: 3px 7px; font: 600 12px/1.3 system-ui, sans-serif; white-space: nowrap;
}
.dot { width: 6px; height: 6px; background: currentColor; border-radius: 50%; }
.sleep { font-weight: 800; letter-spacing: 0.5px; }
.duration { flex-basis: 100%; font-weight: 400; }
progress { flex-basis: 100%; width: 100%; height: 5px; accent-color: #7244bb; }
</style>
