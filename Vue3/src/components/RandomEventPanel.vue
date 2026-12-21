<template>
  <ElCard shadow="never" class="box-card random-event-card">
    <template #header>
      <div class="event-card-header">
        <span>随机运输事件</span>
        <ElTag v-if="activeCount" type="danger" size="small">
          活跃 {{ activeCount }}
        </ElTag>
      </div>
    </template>

    <div v-if="!readOnly" class="event-form">
      <label for="random-event-vehicle">运输车辆</label>
      <ElSelect id="random-event-vehicle" v-model="vehicleId" placeholder="选择运输车辆" size="small" :disabled="disabled" aria-label="运输车辆">
        <ElOption
            v-for="vehicle in vehicles"
            :key="vehicle.vehicleId"
            :label="`${vehicle.licensePlate || `车辆${vehicle.vehicleId}`} · ${statusText(vehicle.status)}`"
            :value="vehicle.vehicleId"
        />
      </ElSelect>
      <label for="congestion-duration">拥堵持续时长（分钟）</label>
      <ElInputNumber id="congestion-duration" v-model="durationMinutes" aria-label="拥堵持续时长（分钟）"
          :min="30"
          :max="240"
          :step="30"
          size="small"
          controls-position="right"
          :disabled="disabled"
      />
      <label for="breakdown-level">故障等级</label>
      <ElSelect id="breakdown-level" v-model="breakdownLevel" size="small" :disabled="disabled" aria-label="故障等级">
        <ElOption label="轻微故障（无需救援）" value="MINOR" />
        <ElOption label="需救援故障" value="ASSISTANCE_REQUIRED" />
        <ElOption label="报废并换车续运" value="REPLACEMENT_REQUIRED" />
      </ElSelect>
      <template v-if="breakdownLevel === 'REPLACEMENT_REQUIRED'">
        <label for="replacement-wait">换车等待时长（分钟）</label>
        <ElInputNumber id="replacement-wait" v-model="replacementWaitMinutes" aria-label="换车等待时长（分钟）" :min="30" :max="180" :step="30" size="small" controls-position="right" :disabled="disabled" />
        <small class="duration-help">只提交换车等待时长；系统将由后端选择兼容的空闲车辆。</small>
      </template>
      <template v-else>
        <template v-if="breakdownLevel === 'ASSISTANCE_REQUIRED'">
          <label for="rescue-wait">救援等待时长（分钟）</label>
          <ElInputNumber id="rescue-wait" v-model="rescueWaitMinutes" aria-label="救援等待时长（分钟）" :min="30" :max="180" :step="30" size="small" controls-position="right" :disabled="disabled" />
        </template>
        <label for="repair-duration">维修时长（分钟）</label>
        <ElInputNumber id="repair-duration" v-model="repairMinutes" aria-label="维修时长（分钟）" :min="30" :max="180" :step="30" size="small" controls-position="right" :disabled="disabled" />
        <small class="duration-help">各阶段须为整数分钟且在 30–180 分钟内；总时长不超过 240 分钟。</small>
      </template>
      <div class="event-actions">
        <ElButton size="small" type="warning" :loading="submitting" :disabled="!vehicleId || disabled" @click="trigger('TRAFFIC_CONGESTION')">
          触发拥堵
        </ElButton>
        <ElButton size="small" type="danger" :loading="submitting" :disabled="!vehicleId || disabled" @click="trigger('VEHICLE_BREAKDOWN')">
          触发故障
        </ElButton>
      </div>
    </div>

    <div v-if="currentRows.length" class="active-event-list">
      <div v-for="row in currentRows" :key="row.id" class="active-event-item"
           :class="{ 'service-preset': row.state === 'pending', 'replacement-event': row.replacement }">
        <strong>{{ row.preset ? '已预设 · ' : '' }}{{ row.title }}</strong>
        <ElButton v-if="row.preset" size="small" @click="emit('cancel-preset', row.preset)">取消预设</ElButton>
        <span>{{ row.vehicle }}</span>
        <small class="service-stop">{{ row.detail }}</small>
      </div>
    </div>
    <div v-if="!activeCount" class="event-empty">当前无活跃事件</div>
    <div v-if="finishedRows.length" class="recent-event-list" aria-label="已结束的随机事件">
      <strong>最近结束的事件</strong>
      <div v-for="row in finishedRows" :key="row.id" class="recent-event-item">
        <span>{{ row.vehicle }} · {{ row.title }}</span>
        <small>{{ row.detail }}</small>
      </div>
    </div>
  </ElCard>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { ElButton, ElCard, ElInputNumber, ElMessage, ElOption, ElSelect, ElTag } from 'element-plus'
import { randomEventApi } from '../api/randomEventApi'
import { activeEventSignature, createEventHistoryTransitionHandler, describeBreakdown, validateRandomEventInput } from '../utils/breakdownPresentation'
import { vehicleStatusPresentation } from '../utils/vehicleStatusPresentation'
import { displayEventDuration } from '../utils/manualVehicleDisplayEvent'

const props = defineProps({
  vehicles: { type: Array, default: () => [] },
  activeEvents: { type: Array, default: () => [] },
  displayEvents: { type: Array, default: () => [] },
  pendingEvents: { type: Array, default: () => [] },
  replacementEvents: { type: Array, default: () => [] },
  displayHistory: { type: Array, default: () => [] },
  disabled: { type: Boolean, default: false },
  resetting: { type: Boolean, default: false },
  readOnly: { type: Boolean, default: false }
})
const emit = defineEmits(['triggered', 'cancel-preset'])

const vehicleId = ref(null)
const durationMinutes = ref(60)
const breakdownLevel = ref('MINOR')
const rescueWaitMinutes = ref(30)
const repairMinutes = ref(60)
const replacementWaitMinutes = ref(60)
const submitting = ref(false)
// 左栏常驻，底部复用同一份展示记录。手动换车在后端也有事件 ID，优先采用续播阶段。
const resolvedEvents = ref([])
const eventRows = computed(() => {
  const rows = new Map()
  function add(event, state, title, detail, extra = {}) {
    const id = String(event.eventId)
    if (rows.has(id)) return
    const plate = event.licensePlate || `车辆 ${event.vehicleId}`
    const vehicle = event.spare ? `${plate} → ${event.spare}` : plate
    rows.set(id, { id, state, title, vehicle, detail, ...extra })
  }
  const backendTitle = event => (event.triggerSource === 'MANUAL' ? '手动' : event.triggerSource === 'AUTO' ? '自动' : '') + event.eventTypeText
  const manualHistory = new Set(props.displayHistory.map(e => String(e.eventId)))
  for (const e of props.replacementEvents) {
    add(e, 'active', '手动故障 · 需要换车', [e.stage, e.error].filter(Boolean).join(' · '), { replacement: true })
  }
  for (const e of props.displayEvents) {
    add(e, 'active', '手动' + e.eventTypeText,
      [e.serviceStop?.poiName, `剩余 ${displayEventDuration(e.remainingSeconds)}（播放时间）`].filter(Boolean).join(' · '))
  }
  for (const e of props.activeEvents) {
    if (manualHistory.has(String(e.eventId))) continue
    const phase = e.eventType === 'VEHICLE_BREAKDOWN' ? describeBreakdown(e) : ''
    add(e, 'active', backendTitle(e), [phase, `已持续 ${formatDelay(e.delaySeconds)}`,
      e.plannedEndTime && `预计结束 ${formatTime(e.plannedEndTime)}（仿真时间）`].filter(Boolean).join(' · '))
  }
  for (const e of props.pendingEvents) {
    add(e, 'pending', '手动' + e.eventTypeText,
      `下一站 ${e.serviceStop.poiName} · 到站后延误 ${e.durationSeconds / 60} 分钟（播放时间）`, { preset: e })
  }
  for (const e of props.displayHistory) {
    const result = e.result || (e.reason === 'ELAPSED' ? '已解除' : '随任务结束')
    add(e, 'finished', '手动' + e.eventTypeText, e.serviceStop
      ? `${result} · ${e.serviceStop.poiName} · 已延误 ${displayEventDuration(e.elapsedSeconds)}` : result)
  }
  for (const e of resolvedEvents.value) {
    const result = e.eventType === 'VEHICLE_BREAKDOWN' ? describeBreakdown(e) : '已解除'
    add(e, 'finished', backendTitle(e), e.resolvedTime ? `${result} · ${formatTime(e.resolvedTime)}（仿真时间）` : result)
  }
  return [...rows.values()]
})
const currentRows = computed(() => eventRows.value.filter(row => row.state !== 'finished'))
const finishedRows = computed(() => eventRows.value.filter(row => row.state === 'finished'))
const activeCount = computed(() => currentRows.value.filter(row => row.state === 'active').length)
defineExpose({ eventRows })

let historyRequest = 0
watch(() => props.resetting, resetting => {
  if (resetting) {
    historyRequest++
    resolvedEvents.value = []
  }
})
const refreshHistory = async () => {
  if (props.resetting) return
  const requestId = ++historyRequest
  const history = await randomEventApi.getHistory(20)
  if (requestId === historyRequest) resolvedEvents.value = (history || []).filter(e => e.status === 'RESOLVED')
}
onMounted(() => refreshHistory().catch(() => {}))
const handleActiveEventTransition = createEventHistoryTransitionHandler(() => refreshHistory().catch(() => {}))
watch(() => activeEventSignature(props.activeEvents), handleActiveEventTransition)

watch(breakdownLevel, level => {
  if (level === 'REPLACEMENT_REQUIRED') {
    replacementWaitMinutes.value = 60
    return
  }
  rescueWaitMinutes.value = level === 'MINOR' ? 0 : 30
  repairMinutes.value = level === 'MINOR' ? 60 : 90
})

watch(() => props.vehicles, (vehicles) => {
  if (vehicleId.value && !vehicles.some(vehicle => vehicle.vehicleId === vehicleId.value)) {
    vehicleId.value = null
  }
}, { deep: true })

const trigger = async (eventType) => {
  if (!vehicleId.value || submitting.value) return
  const options = eventType === 'VEHICLE_BREAKDOWN'
      ? breakdownLevel.value === 'REPLACEMENT_REQUIRED'
        ? { breakdownLevel: breakdownLevel.value, replacementWaitMinutes: replacementWaitMinutes.value }
        : { breakdownLevel: breakdownLevel.value, rescueWaitMinutes: breakdownLevel.value === 'MINOR' ? 0 : rescueWaitMinutes.value, repairMinutes: repairMinutes.value }
      : { durationMinutes: durationMinutes.value }
  const validationError = validateRandomEventInput(eventType, options)
  if (validationError) {
    ElMessage.error(validationError)
    return
  }
  submitting.value = true
  try {
    await randomEventApi.trigger(eventType, vehicleId.value, options)
    ElMessage.success(eventType === 'TRAFFIC_CONGESTION' ? '交通拥堵已触发' : '车辆故障已触发')
    emit('triggered')
    await refreshHistory().catch(() => {})
  } catch (error) {
    ElMessage.error(error?.response?.data?.message || error?.message || '随机事件触发失败')
  } finally {
    submitting.value = false
  }
}

const statusText = status => vehicleStatusPresentation(status).text

const formatTime = (value) => value ? String(value).replace('T', ' ').slice(0, 16) : '-'
const formatDelay = (seconds) => {
  const totalMinutes = Math.max(0, Math.floor(Number(seconds || 0) / 60))
  const hours = Math.floor(totalMinutes / 60)
  const minutes = totalMinutes % 60
  return hours > 0 ? `${hours}小时${minutes}分` : `${minutes}分`
}
</script>

<style scoped>
.event-card-header,
.event-actions,
.active-event-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.event-form {
  display: grid;
  gap: 10px;
}

.event-actions .el-button {
  flex: 1;
  margin: 0;
}

.active-event-list {
  margin-top: 12px;
  display: grid;
  gap: 8px;
}
.recent-event-list { color: #303133; margin-top: 12px; display: grid; gap: 6px; padding-top: 10px; border-top: 1px solid #ebeef5; font-size: 12px; }
.recent-event-item { display: grid; gap: 2px; padding: 7px; border-radius: 6px; background: #f5f7fa; }
.recent-event-item small { color: #606266; }

.active-event-item {
  color: #303133;
  padding: 8px;
  border-radius: 6px;
  background: #fff4e6;
  font-size: 12px;
  flex-wrap: wrap;
}

.active-event-item small {
  color: #606266;
}
.service-preset { gap: 5px; background: #eef5ff; color: #194b82; }
.service-preset small, .service-stop { flex-basis: 100%; overflow-wrap: anywhere; }

.replacement-event { background: #fff1f0; gap: 5px 8px; overflow-wrap: anywhere; }
.replacement-event strong, .replacement-event .replacement-error { color: #ac3030; }
.replacement-event small { flex-basis: 100%; }

.event-empty {
  margin-top: 10px;
  color: #909399;
  font-size: 12px;
  text-align: center;
}
.duration-help { color: #606266; line-height: 1.5; }
</style>
