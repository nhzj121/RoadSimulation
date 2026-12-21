<template>
  <div class="optimization-progress">
    <div class="readout">
      <h2>{{ heading }}</h2>
      <el-tag size="small" effect="light" :type="isComplete ? 'success' : isVerifying ? 'warning' : 'info'">
        {{ statusLabel }}
      </el-tag>
    </div>
    <dl class="task-details">
      <div><dt>任务编号</dt><dd>{{ job.jobId }}</dd></div>
      <div><dt>运行规格</dt><dd>{{ job.runSpecKey }} / Revision {{ job.revision }}</dd></div>
    </dl>

    <div class="progress-section">
      <div class="readout">
        <h3>整体进度</h3>
        <p>已走过 {{ progress.overall.resolvedStages }} / {{ progress.overall.totalStages }} 个阶段</p>
      </div>
      <el-progress :percentage="overallPercent" :stroke-width="10" :show-text="false" aria-label="整体阶段进度" />
      <ol class="stages" aria-label="实验阶段">
        <li v-for="(stage, index) in stages" :key="stage.key"
            :class="stageState(stage.key, index)" :aria-current="progress.stage === stage.key ? 'step' : undefined">
          <span class="stage-marker" aria-hidden="true">{{ stageMarker(stage.key, index) }}</span>
          <span>{{ stage.label }}<span v-if="stageState(stage.key, index) === 'skipped'" class="skip-label">（跳过）</span></span>
        </li>
      </ol>
    </div>

    <div v-if="currentRun" class="progress-section">
      <div class="readout">
        <h3 v-if="currentRun.candidateNumber != null">当前仿真 · 第 {{ currentRun.candidateNumber }} 次 GA 候选评估</h3>
        <h3 v-else>当前仿真 · {{ runLabels[currentRun.kind] }}</h3>
        <p>已完整记录 {{ currentRun.recordedLoops }} / {{ currentRun.requestedLoops }} 轮</p>
      </div>
      <el-progress :percentage="runPercent" :show-text="false" aria-label="当前仿真轮次进度" />
      <p v-if="activityLabels[currentRun.activity]" class="activity" role="status">{{ activityLabels[currentRun.activity] }}</p>
    </div>
    <p v-if="progress.seedOrigin" class="seed-origin">{{ seedLabels[progress.seedOrigin] }}</p>
    <p v-if="isComplete && progress.stopReason === 'NO_DEMAND'" class="activity">本次规格没有运输需求，已结束实验。</p>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { SandboxJobView, SandboxOptimizationProgress, SandboxOptimizationStage } from '../../types/sandbox'
import { taskLabel } from '../../sandbox/execution'

const props = defineProps<{ job: SandboxJobView; progress: SandboxOptimizationProgress }>()
const stages: { key: SandboxOptimizationStage; label: string }[] = [
  { key: 'PREPARING', label: '准备与编译' },
  { key: 'HEURISTIC_SOURCE', label: '获取启发式种子' },
  { key: 'BASELINE', label: '基线评估' },
  { key: 'HEURISTIC_SEED', label: '种子方案评估' },
  { key: 'GA_SEARCH', label: 'GA 候选搜索' },
  { key: 'FINALIZING', label: '结果归档' }
]
const runLabels = {
  HEURISTIC_SOURCE: '启发式种子来源', BASELINE: '基线方案',
  HEURISTIC_SEED: '启发式种子方案', CANDIDATE: 'GA 候选方案'
}
const activityLabels = {
  STARTING: '正在启动仿真', SIMULATING: '', VERIFYING: '结果核验中',
  VERIFIED: '本次仿真结果已核验', STOPPED: '本次仿真已停止'
}
const seedLabels = {
  CACHE: '启发式种子已从缓存复用',
  LEDGER: '启发式种子已从历史执行记录复用',
  RUN: '启发式种子由本次仿真生成'
}
const currentRun = computed(() => props.progress.currentRun)
const isComplete = computed(() => props.progress.stage === 'COMPLETE')
const isVerifying = computed(() => currentRun.value?.activity === 'VERIFYING')
const isActive = computed(() => !props.job.attentionRequired && ['PREPARING', 'RUNNING'].includes(props.job.status))
const stageLabel = computed(() => stages.find(stage => stage.key === props.progress.stage)?.label)
const heading = computed(() => {
  if (isComplete.value) return '实验已完成'
  if (props.job.attentionRequired) return '需人工检查'
  if (isVerifying.value && isActive.value) return '结果核验中'
  if (!isActive.value) return taskLabel(props.job.status)
  if (props.progress.stage === 'GA_SEARCH') return currentRun.value ? 'GA 候选评估中' : '正在搜索 GA 候选方案'
  return stageLabel.value
})
const statusLabel = computed(() => {
  if (isComplete.value) return '已完成'
  if (!isActive.value) return stageLabel.value
  return isVerifying.value ? '核验中' : '运行中'
})
const overallPercent = computed(() => percent(props.progress.overall.resolvedStages, props.progress.overall.totalStages))
const runPercent = computed(() => currentRun.value ? percent(currentRun.value.recordedLoops, currentRun.value.requestedLoops) : 0)

function percent(completed: number, total: number) {
  return total > 0 ? Math.min(100, Math.max(0, 100 * completed / total)) : 0
}

function stageState(key: SandboxOptimizationStage, index: number) {
  if (key === props.progress.stage) return 'current'
  if (index >= props.progress.overall.resolvedStages) return 'pending'
  if ((key === 'HEURISTIC_SEED' && props.progress.seedEvaluationSkipped)
      || (index > 0 && props.progress.stopReason === 'NO_DEMAND')) return 'skipped'
  return 'passed'
}

function stageMarker(key: SandboxOptimizationStage, index: number) {
  const state = stageState(key, index)
  if (state === 'passed') return '✓'
  if (state === 'skipped') return '–'
  return index + 1
}
</script>

<style scoped>
.optimization-progress { margin-bottom: 12px; }
.readout { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 4px 12px; }
.readout h2 { font-weight: 600; }
.readout h3 { font-size: 15px; font-weight: 600; }
.task-details { display: flex; flex-wrap: wrap; gap: 4px 24px; margin-top: 8px; }
.task-details div { display: flex; flex-wrap: wrap; gap: 0 8px; }
.task-details dt { color: #606266; }
.task-details dd { overflow-wrap: anywhere; }
.progress-section { border-top: 1px solid #dcdfe6; margin-top: 12px; padding-top: 12px; }
.progress-section .el-progress { margin-top: 8px; }
.stages {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 8px;
  padding: 0;
  margin-top: 9px;
  list-style: none;
}
.stages li { display: flex; align-items: flex-start; gap: 5px; color: #606266; font-size: 13px; }
.stage-marker {
  display: inline-grid;
  place-items: center;
  flex: none;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: #ebeef5;
}
.passed .stage-marker { background: #ecf5ff; color: #215d9c; }
.current .stage-marker { background: #215d9c; color: #fff; }
.current > :last-child { color: #215d9c; font-weight: 600; }
.activity, .seed-origin { margin-top: 8px; }
.optimization-progress .seed-origin { color: #326b2a; }
@media (max-width: 650px) {
  .stages { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 360px) {
  .stages { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
