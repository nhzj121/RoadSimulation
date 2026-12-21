<template>
  <!-- Phase 6C：独立评价主视图覆盖地图工作区，但保留全局导航栏。 -->
  <section class="evaluation-dashboard-shell" aria-label="实时评价看板">
    <div class="evaluation-dashboard">
      <header class="evaluation-topbar">
        <div>
          <div class="evaluation-eyebrow">REAL-TIME EVALUATION SNAPSHOT</div>
          <h2>实时运输评价</h2>
          <p>{{ evaluationSource ? '展示所选沙箱执行的已提交评价快照' : '数据来自每轮业务推进结束后生成的同版本后端快照' }}</p>
        </div>
        <div class="evaluation-topbar-actions">
          <span class="evaluation-connection" :class="connectionClass">
            <i></i>{{ connectionText }}
          </span>
          <ElButton type="primary" plain @click="emit('back')">返回地图</ElButton>
        </div>
      </header>

      <div v-if="networkError" class="evaluation-alert evaluation-alert--error">
        {{ networkError }}；已保留最近一次成功快照，下一轮将自动重试。
      </div>

      <div v-if="waitingForSnapshot" class="evaluation-empty-state">
        <div class="evaluation-empty-icon">∿</div>
        <h3>等待首个评价快照</h3>
        <p>仿真完成至少一个业务循环后，此页面会自动显示并持续更新。</p>
      </div>

      <template v-else-if="snapshot">
        <section class="evaluation-run-summary">
          <div class="evaluation-run-heading">
            <div>
              <span class="evaluation-label">{{ evaluationSource ? '沙箱执行编号' : '运行标识' }}</span>
              <strong :title="evaluationSource?.preferredRunId ?? snapshot.simulationRunId">{{ evaluationSource?.preferredRunId ?? snapshot.simulationRunId }}</strong>
            </div>
            <span class="evaluation-status-badge" :class="snapshotStatusClass">
              {{ snapshotStatusText }}
            </span>
          </div>
          <div class="evaluation-meta-grid">
            <div><span>运行类型</span><strong>{{ runKindText }}</strong></div>
            <div><span>循环序号</span><strong>{{ snapshot.loopIndex }}</strong></div>
            <div><span>快照版本</span><strong>{{ snapshot.snapshotRevision }}</strong></div>
            <div><span>仿真时间</span><strong>{{ formattedSimTime }}</strong></div>
            <div><span>本轮处理任务</span><strong>{{ snapshot.processedAssignmentCount }}</strong></div>
            <div><span>本轮失败任务</span><strong>{{ snapshot.failedAssignmentCount }}</strong></div>
          </div>
          <div class="evaluation-thresholds">
            <span>低载阈值 {{ formatRatio(snapshot.thresholds.lowLoadRatioThreshold) }}</span>
            <span>满载阈值 {{ formatRatio(snapshot.thresholds.fullLoadRatioThreshold) }}</span>
            <span v-if="evaluationSource">最大服务等待 {{ formatPlainNumber(snapshot.thresholds.maxServiceWaitSeconds, 0) }} s</span>
            <!-- Phase 8：只展示后端冻结的模型版本，不在前端复制或解释排放系数。 -->
            <span>排放模型 {{ snapshot.energyEmissionModel.modelId }}</span>
            <span>契约 v{{ snapshot.contractVersion }}</span>
          </div>
          <div
            v-if="displayedEvaluationWarnings.length"
            class="evaluation-warning-stack"
            aria-live="polite"
          >
            <!-- Phase 7E-R：机器码、用户提示和事实详情分层展示，避免一行红字承担全部诊断职责。 -->
            <article
              v-for="warning in displayedEvaluationWarnings"
              :key="warning.key"
              class="evaluation-warning"
              :class="`evaluation-warning--${warning.level}`"
            >
              <div class="evaluation-warning-heading">
                <span>{{ warningLevelText(warning.level) }}</span>
                <strong>{{ warning.title }}</strong>
                <code v-if="warning.code">{{ warning.code }}</code>
              </div>
              <p>{{ warning.message }}</p>
              <details v-if="warning.details.length" class="evaluation-warning-details">
                <summary>查看详细信息（{{ warning.details.length }}）</summary>
                <ul>
                  <li
                    v-for="(detail, detailIndex) in warning.details"
                    :key="`${warning.key}-${detailIndex}`"
                  >
                    {{ detail }}
                  </li>
                </ul>
              </details>
            </article>
          </div>
        </section>

        <section v-if="visibleObjectiveIds.length" class="evaluation-section evaluation-objectives-section">
          <div class="evaluation-section-heading">
            <div>
              <span class="evaluation-section-kicker">GLOBAL OBJECTIVES</span>
              <h3>全局优化指标</h3>
              <p>各项取自同轮评价快照。<template v-if="visibleObjectiveIds.includes('terminalDeliveredTonnes') && visibleObjectiveIds.includes('cargoDeliveredTonnes')">末端运输吨位已包含在累计运输吨位中。</template></p>
            </div>
          </div>
          <div class="evaluation-objective-grid">
            <article
              v-for="metricId in visibleObjectiveIds"
              :key="metricId"
              class="evaluation-objective-card"
              :class="metricObjectiveClass(metricById(metricId))"
            >
              <div class="evaluation-objective-head">
                <span>优化目标 {{ objectiveMetricIds.indexOf(metricId) + 1 }}</span>
                <small :class="metricStatusClass(metricById(metricId))">
                  {{ objectiveStatus(metricById(metricId)) }}
                </small>
              </div>
              <strong>{{ objectiveText(metricById(metricId), snapshot?.contractVersion) }}</strong>
              <p :title="objective(metricId)?.hint">{{ objectiveName(metricId) }}</p>
              <div class="evaluation-objective-foot">
                <span>评价方向</span>
                <strong>{{ direction(metricId) }}</strong>
              </div>
            </article>
          </div>

          <article v-if="evaluationSource" class="evaluation-service-constraint" :class="serviceConstraintClass">
            <div class="evaluation-service-main">
              <span class="evaluation-service-icon">P95</span>
              <div>
                <span>等待服务约束</span>
                <strong>{{ serviceConstraintText }}</strong>
                <small :title="metricById('waitingServiceCompliant')?.reason || ''">
                  {{ metricById('waitingServiceCompliant')?.reason || '货物和任务 P95 等待均不得超过冻结阈值' }}
                </small>
              </div>
            </div>
            <div class="evaluation-service-values">
              <div>
                <span>货物 P95</span>
                <strong>{{ formatMetric(metricById('cargoP95WaitSeconds')) }}</strong>
              </div>
              <div>
                <span>任务 P95</span>
                <strong>{{ formatMetric(metricById('taskP95ServiceWaitSeconds')) }}</strong>
              </div>
              <div>
                <span>约束阈值</span>
                <strong>{{ formatPlainNumber(snapshot.thresholds.maxServiceWaitSeconds, 0) }} s</strong>
              </div>
            </div>
          </article>
        </section>

        <section class="evaluation-section evaluation-domain-section">
          <div class="evaluation-section-heading">
            <div>
              <span class="evaluation-section-kicker">DOMAIN METRICS</span>
              <h3>车辆、货物、任务与外部环境</h3>
              <p v-if="evaluationSource">按对象切换查看本轮评价；指标状态和不可用原因保持后端原始口径。</p>
              <p v-else>按对象查看本轮评价结果。</p>
            </div>
          </div>

          <div class="evaluation-domain-layout">
            <nav class="evaluation-domain-tabs" aria-label="评价对象">
              <button
                v-for="group in displayedMetricGroups"
                :key="group.key"
                type="button"
                :class="{ active: activeMetricGroup.key === group.key }"
                :aria-pressed="activeMetricGroup.key === group.key"
                @click="activeMetricGroupKey = group.key"
              >
                <span>{{ group.title }}</span>
                <strong v-if="evaluationSource">{{ groupSummary(group.key).available }}/{{ groupSummary(group.key).total }}</strong>
                <strong v-else>{{ group.metricIds.length }}</strong>
                <small>可用指标</small>
              </button>
            </nav>

            <div v-if="activeMetricGroup" class="evaluation-domain-content">
              <header class="evaluation-domain-content-head">
                <div>
                  <h4>{{ activeMetricGroup.title }}</h4>
                  <p>{{ activeMetricGroup.description }}</p>
                </div>
                <div v-if="evaluationSource" class="evaluation-domain-statuses">
                  <span v-if="activeMetricGroupSummary.pending">{{ activeMetricGroupSummary.pending }} 暂不可用</span>
                  <span v-if="activeMetricGroupSummary.unsupported">{{ activeMetricGroupSummary.unsupported }} 不支持</span>
                  <span v-if="activeMetricGroupSummary.invalid" class="is-invalid">{{ activeMetricGroupSummary.invalid }} 无效</span>
                </div>
              </header>

              <!-- 仅车辆首图使用前端地图口径；其它对象指标、外部环境及历史区域保持原快照口径。 -->
              <EvaluationDomainMetrics
                v-if="activeMetricGroup.key !== 'environment'"
                :key="activeMetricGroup.key"
                :snapshot="snapshot"
                :group-key="activeMetricGroup.key"
                :ordinary="!evaluationSource"
              >
                <template #vehicle-state>
                  <VehicleDisplayStatusChart :visible-vehicles="visibleVehicles" :activity-chart="vehicleActivityChart" :recorded="!!evaluationSource" />
                </template>
              </EvaluationDomainMetrics>
              <component
                :is="activeMetricGroup.key === 'environment' ? 'div' : 'details'"
                v-if="activeMetricGroup.metricIds.length || evaluationSource"
                :key="`metric-details-${activeMetricGroup.key}`"
                class="evaluation-domain-details"
              >
                <summary v-if="activeMetricGroup.key !== 'environment'">完整指标明细（{{ activeMetricGroup.metricIds.length }} 项）</summary>
                <div class="evaluation-metric-table">
                  <div class="evaluation-metric-row evaluation-metric-row--head">
                    <span>指标</span><span>当前值</span><span>单位</span><span>状态/说明</span>
                  </div>
                  <div
                    v-for="metricId in activeMetricGroup.metricIds"
                    :key="metricId"
                    class="evaluation-metric-row"
                    :class="metricRowClass(metricById(metricId))"
                  >
                    <span class="evaluation-metric-name" data-label="指标">{{ objectiveName(metricId, metricById(metricId)?.displayName) }}</span>
                    <strong class="evaluation-metric-value" data-label="当前值">{{ formatMetricValueOnly(metricById(metricId)) }}</strong>
                    <span class="evaluation-metric-unit" data-label="单位">{{ metricUnitText(metricById(metricId)) }}</span>
                    <div class="evaluation-metric-state" data-label="状态/说明">
                      <span
                        class="evaluation-metric-status-pill"
                        :class="metricStatusClass(metricById(metricId))"
                      >
                        {{ objective(metricId) ? objectiveStatus(metricById(metricId)) : metricStatusText(metricById(metricId)) }}
                      </span>
                      <details
                        v-if="hasLongMetricReason(metricById(metricId))"
                        class="evaluation-metric-reason-details"
                      >
                        <summary>查看说明</summary>
                        <small>{{ metricById(metricId)?.reason }}</small>
                      </details>
                      <small v-else-if="metricById(metricId)?.reason" class="evaluation-metric-reason">
                        {{ metricById(metricId)?.reason }}
                      </small>
                    </div>
                  </div>
                </div>
              </component>
            </div>
          </div>
        </section>

        <section v-if="evaluationSource" class="evaluation-section evaluation-deferred-section">
          <div class="evaluation-section-heading">
            <div>
              <h3>完整契约覆盖概览</h3>
              <p>按本轮快照汇总各类指标状态，保留缺失或不适用的原因。</p>
            </div>
          </div>
          <details class="evaluation-contract-details">
            <summary>查看四类指标的数据可用性汇总</summary>
            <div class="evaluation-deferred-grid">
              <div v-for="summary in deferredSummaries" :key="summary.key" class="evaluation-deferred-card">
                <span>{{ summary.title }}</span>
                <strong>{{ summary.available }}/{{ summary.total }} 项可用</strong>
                <div class="evaluation-deferred-counts">
                  <span v-if="summary.pending">{{ summary.pending }} 项暂不可用</span>
                  <span v-if="summary.unsupported">{{ summary.unsupported }} 项不支持</span>
                  <span v-if="summary.notApplicable">{{ summary.notApplicable }} 项不适用</span>
                  <span v-if="summary.invalid">{{ summary.invalid }} 项无效</span>
                </div>
                <small :title="summary.reason">{{ summary.reason }}</small>
              </div>
            </div>
          </details>
        </section>

        <footer class="evaluation-footer">
          <span v-if="evaluationSource">当前评价对应第 {{ snapshot.loopIndex + 1 }} 个完整轮次</span>
          <template v-else>
            <span>每 1 s 自动读取最新完整快照</span>
            <span>最近成功读取：{{ lastSuccessfulReadText }}</span>
          </template>
        </footer>
      </template>

      <!-- Phase 9C：历史区不依赖当前 latest；reset 后仍能读取此前持久化运行。 -->
      <section class="evaluation-section evaluation-history-section">
        <div class="evaluation-section-heading">
          <div>
            <h3>历史、趋势与运行对比</h3>
            <p>{{ evaluationSource ? '沙箱已提交记录 · 趋势按原始轮次展示，对比使用各执行最终快照。' : '历史跨 reset 保留；趋势按原始 loop 展示，对比使用各运行最终快照。' }}</p>
          </div>
          <ElButton :loading="historyLoading" @click="refreshHistory">刷新历史</ElButton>
        </div>

        <div v-if="historyError" class="evaluation-alert evaluation-alert--error">
          {{ historyError }}
        </div>
        <div v-if="!historyLoading && !runSummaries.length" class="evaluation-history-empty">
          尚无持久化评价历史；完成一个业务循环后即可查询。
        </div>

        <template v-if="runSummaries.length">
          <div class="evaluation-history-controls">
            <label>
              <span>历史运行</span>
              <select v-model="selectedHistoryRunId" @change="loadSelectedHistory">
                <option v-for="run in runSummaries" :key="run.simulationRunId" :value="run.simulationRunId">
                  {{ runLabel(run) }}
                </option>
              </select>
            </label>
            <label v-if="evaluationSource || historyMetricOptions.length">
              <span>趋势指标</span>
              <select v-model="selectedTrendMetricId" @change="loadSelectedTrend">
                <option v-for="metric in historyMetricOptions" :key="metric.metricId" :value="metric.metricId">
                  {{ objectiveName(metric.metricId, metric.displayName) }}（{{ metric.metricId }}）
                </option>
              </select>
            </label>
            <div v-if="!evaluationSource" class="evaluation-history-actions">
              <ElButton :disabled="!selectedHistoryRunId" :loading="exporting" @click="exportHistory('csv')">
                下载 CSV
              </ElButton>
              <ElButton :disabled="!selectedHistoryRunId" :loading="exporting" @click="exportHistory('json')">
                下载 JSON
              </ElButton>
            </div>
          </div>

          <div v-if="selectedHistorySummary" class="evaluation-history-summary">
            <span>契约 {{ selectedHistorySummary.contractVersion ? 'v' + selectedHistorySummary.contractVersion : '--' }}</span>
            <span>{{ selectedHistorySummary.snapshotCount }} 个快照</span>
            <span>loop {{ selectedHistorySummary.firstLoopIndex }}～{{ selectedHistorySummary.lastLoopIndex }}</span>
            <span>末轮状态 {{ selectedHistorySummary.latestStatus ? snapshotStatusLabel(selectedHistorySummary.latestStatus) : '--' }}</span>
          </div>

          <div class="evaluation-history-grid">
            <div v-if="evaluationSource || historyMetricOptions.length" class="evaluation-trend-column">
              <div class="evaluation-analysis-heading">
                <div>
                  <h4>指标趋势</h4>
                  <p>{{ selectedTrendMetricDisplayName }} · {{ latestTrendMetricText }}</p>
                </div>
                <span>{{ trend?.points.length || 0 }} 个历史快照</span>
              </div>
              <EvaluationTrendChart
                :trend="trend"
                :metric-id="selectedTrendMetricId"
                :loading="historyLoading"
              />

              <details class="evaluation-raw-trend-details">
                <summary>查看原始趋势数据（{{ displayedTrendPoints.length }}）</summary>
                <div class="evaluation-compact-table">
                  <div class="evaluation-compact-row evaluation-compact-row--head">
                    <span>Loop</span><span>Revision</span><span>仿真时间</span><span>指标值</span>
                  </div>
                  <div v-for="point in displayedTrendPoints" :key="point.snapshotRevision" class="evaluation-compact-row">
                    <span>{{ point.loopIndex }}</span>
                    <span>{{ point.snapshotRevision }}</span>
                    <span>{{ formatSimTime(point.simTime) }}</span>
                    <span>{{ formatMetric(point.metrics[selectedTrendMetricId] || null) }}</span>
                  </div>
                </div>
              </details>
            </div>

            <details class="evaluation-snapshot-details">
              <summary>查看快照历史（最近 {{ displayedHistorySnapshots.length }} 条）</summary>
              <div class="evaluation-compact-table">
                <div class="evaluation-compact-row evaluation-compact-row--head">
                  <span>Loop</span><span>Revision</span><span>仿真时间</span><span>状态</span>
                </div>
                <div v-for="item in displayedHistorySnapshots" :key="item.snapshotRevision" class="evaluation-compact-row">
                  <span>{{ item.loopIndex }}</span>
                  <span>{{ item.snapshotRevision }}</span>
                  <span>{{ formatSimTime(item.simTime) }}</span>
                  <span>{{ snapshotStatusLabel(item.snapshotStatus) }}</span>
                </div>
              </div>
            </details>
          </div>

          <div class="evaluation-comparison-controls">
            <label>
              <span>左侧基线</span>
              <select v-model="leftRunId">
                <option v-for="run in runSummaries" :key="`left-${run.simulationRunId}`" :value="run.simulationRunId">
                  {{ runLabel(run) }}
                </option>
              </select>
            </label>
            <label>
              <span>右侧对比</span>
              <select v-model="rightRunId">
                <option v-for="run in runSummaries" :key="`right-${run.simulationRunId}`" :value="run.simulationRunId">
                  {{ runLabel(run) }}
                </option>
              </select>
            </label>
            <ElButton
              type="primary"
              plain
              :disabled="!leftRunId || !rightRunId || leftRunId === rightRunId"
              :loading="comparisonLoading"
              @click="loadComparison"
            >比较最终快照</ElButton>
          </div>

          <section v-if="comparison && (evaluationSource || displayedComparisonMetrics.length)" class="evaluation-comparison-analysis">
            <div class="evaluation-comparison-analysis-head">
              <div>
                <h4>单指标最终快照对比</h4>
                <p>比较两次运行的最终快照。旧版未记录末端吨位，新旧版本仅比较口径一致的五项指标。</p>
              </div>
              <label>
                <span>对比指标</span>
                <select v-model="selectedComparisonMetricId">
                  <option
                    v-for="metric in displayedComparisonMetrics"
                    :key="`comparison-chart-${metric.metricId}`"
                    :value="metric.metricId"
                  >
                    {{ objectiveName(metric.metricId, metric.displayName) }}（{{ metric.metricId }}）
                  </option>
                </select>
              </label>
            </div>
            <EvaluationRunComparisonChart
              :comparison="comparison"
              :metric-id="selectedComparisonMetricId"
            />
          </section>

          <div v-if="comparison && (evaluationSource || displayedComparisonMetrics.length)" class="evaluation-comparison-table">
            <div class="evaluation-comparison-row evaluation-comparison-row--head">
              <span>指标</span><span>A · 左侧最终值</span><span>B · 右侧最终值</span><span>差值（B−A）</span><span>相对变化</span>
            </div>
            <div v-for="metric in displayedComparisonMetrics" :key="metric.metricId" class="evaluation-comparison-row">
              <span>{{ objectiveName(metric.metricId, metric.displayName) }}</span>
              <span>{{ comparisonCell(metric, 'left') }}</span>
              <span>{{ comparisonCell(metric, 'right') }}</span>
              <span :title="metric.incompatibilityReason">{{ metric.incompatibilityReason ? '不可比较' : objective(metric.metricId) ? objectiveDelta(metric.metricId, metric.rightMinusLeft) : formatComparisonDelta(metric.rightMinusLeft, metric.unit) }}
                <b v-if="!metric.incompatibilityReason" :data-change="changeLabel(metric.metricId, metric.rightMinusLeft)">{{ changeLabel(metric.metricId, metric.rightMinusLeft) }}</b>
              </span>
              <span>{{ metric.relativeChangeRatio == null ? '—' : signed(metric.relativeChangeRatio * 100, 2) + '%' }}</span>
            </div>
          </div>
        </template>
      </section>
    </div>
  </section>
</template>

<script setup lang="ts">
import { objective, objectiveIds as objectiveMetricIds, objectiveName, direction, objectiveText, objectiveStatus, changeLabel, objectiveDelta, canCompare, signed } from '../utils/evaluationObjectives'
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { ElButton } from 'element-plus';
import EvaluationDomainMetrics from './EvaluationDomainMetrics.vue';
import VehicleDisplayStatusChart from './VehicleDisplayStatusChart.vue';
import type { VisibleVehicleDisplay } from '../utils/simulationWorkspacePresentation';
import type { DomainChartModel } from '../utils/evaluationDomainPresentation';
import type { SimulationEvaluationFeedState } from '../composables/useSimulationEvaluationFeed';
import EvaluationRunComparisonChart from './EvaluationRunComparisonChart.vue';
import EvaluationTrendChart from './EvaluationTrendChart.vue';
import {
  downloadEvaluationHistory,
  fetchEvaluationHistory,
  fetchLatestEvaluationSnapshot,
  fetchEvaluationRunComparison,
  fetchEvaluationRuns,
  fetchEvaluationTrend,
  isEvaluationRequestCanceled
} from '../api/evaluationApi';
import { shouldAcceptEvaluationSnapshot } from '../utils/evaluationSnapshotPolicy';
import { evaluationWarningsForDisplay, showOrdinaryMetric } from '../utils/temporaryDisplaySettings';
import type { WorkspaceEvaluationRun, WorkspaceEvaluationSource } from '../sandbox/workspaceEvaluation';
import type {
  EvaluationMetricComparison,
  EvaluationMetricValue,
  EvaluationMetricValueStatus,
  EvaluationRunComparison,
  EvaluationSnapshot,
  EvaluationTrend
} from '../types/evaluation';

type EvaluationWarningLevel = 'error' | 'warning';

interface EvaluationWarning {
  key: string;
  level: EvaluationWarningLevel;
  title: string;
  message: string;
  code: string | null;
  details: string[];
}

/** Phase 6C：由父级切回地图；评价页本身不控制仿真生命周期。 */
// 车辆首图只读透传父页面现有展示数据，不参与本页后端评价轮询。
const props = defineProps<{ visibleVehicles?: VisibleVehicleDisplay[]; vehicleActivityChart?: DomainChartModel;
  sharedFeedState?: SimulationEvaluationFeedState; evaluationSource?: WorkspaceEvaluationSource }>();
const emit = defineEmits<{ (event: 'back'): void }>();

const POLL_INTERVAL_MS = 1000;
const snapshot = ref<EvaluationSnapshot | null>(null);
const waitingForSnapshot = ref(true);
const networkError = ref('');
const polling = ref(false);
const lastSuccessfulReadAt = ref<Date | null>(null);
let pollingTimer: number | null = null;
let activeRequest: AbortController | null = null;

// 有父级共享源时只镜像展示状态，不另起 latest 请求；独立挂载仍保留原兼容轮询。
watch(() => [props.sharedFeedState?.snapshot, props.sharedFeedState?.waitingForSnapshot,
  props.sharedFeedState?.networkError, props.sharedFeedState?.polling, props.sharedFeedState?.lastSuccessfulReadAt], () => {
  const feed = props.sharedFeedState;
  if (!feed) return;
  snapshot.value = feed.snapshot;
  waitingForSnapshot.value = feed.waitingForSnapshot;
  networkError.value = feed.networkError;
  polling.value = feed.polling;
  lastSuccessfulReadAt.value = feed.lastSuccessfulReadAt ? new Date(feed.lastSuccessfulReadAt) : null;
}, { immediate: true, flush: 'sync' });

// Phase 9C：历史状态与实时轮询解耦，历史请求失败不能清空当前 latest 快照。
const runSummaries = ref<WorkspaceEvaluationRun[]>([]);
const historySnapshots = ref<EvaluationSnapshot[]>([]);
const trend = ref<EvaluationTrend | null>(null);
const comparison = ref<EvaluationRunComparison | null>(null);
const selectedHistoryRunId = ref('');
const selectedTrendMetricId = ref('emptyMileageRatio');
const selectedComparisonMetricId = ref('emptyMileageRatio');
const leftRunId = ref('');
const rightRunId = ref('');
const historyLoading = ref(false);
const comparisonLoading = ref(false);
const exporting = ref(false);
const historyError = ref('');
let historyRequest: AbortController | undefined;
let comparisonRequest: AbortController | undefined;

/**
 * 前端展示排除项：只隐藏当前领域模型明确不适用的“未分配任务数”。
 * 后端契约、快照历史和导出数据继续保留该指标，避免破坏接口兼容性。
 */
const FRONTEND_HIDDEN_METRIC_IDS = new Set(['taskUnassignedCount']);

/** Phase 9C：按后端契约顺序展示指标；明确排除的指标不进入可视化区域。 */
const activeMetricGroupKey = ref('vehicle');

const coreMetricGroups = Object.freeze([
  {
    key: 'vehicle',
    title: '车辆运行',
    description: '车辆状态与后端逐路段实际执行里程。',
    metricIds: [
      'vehicleTotalCount',
      'vehicleAvailableCount',
      'vehicleInTransportCount',
      'vehicleEmptyDrivingCount',
      'vehicleLoadedDrivingCount',
      'vehicleTotalExecutedDistanceKm',
      'vehicleEmptyExecutedDistanceKm',
      'vehicleEmptyMileageRatio',
      'vehicleCurrentLoadTonnes',
      'vehicleRatedCapacityTonnes',
      'vehicleDistanceWeightedLoadRatio',
      'vehicleRemainingCapacityTonnes',
      'vehicleLowLoadRatio',
      'vehicleFullLoadRatio',
      // Phase 9A-3：车辆可用空闲等待只作利用率解释，不参与全局服务约束。
      'vehicleCumulativeWaitSeconds',
      'vehicleP95WaitSeconds',
      // Phase 8：车辆能耗与排放直接展示后端累计事实，前端不再估算。
      'vehicleTotalEnergy',
      'vehicleTotalEmissionKg',
      'vehicleEmissionIntensity'
    ]
  },
  {
    key: 'cargo',
    title: '货物履约',
    description: '末端运输吨位是累计运输吨位的一部分，仅统计送达加工链最终接收节点的货物。',
    metricIds: [
      'cargoRequiredTonnes',
      'cargoUnassignedTonnes',
      'cargoAssignedNotLoadedTonnes',
      'cargoInTransitTonnes',
      'cargoDeliveredTonnes',
      'terminalDeliveredTonnes',
      'cargoDeliveryAchievementRatio',
      'cargoUnmetTonnes',
      // Phase 9A-3：货物等待三项直接展示后端账本结果，前端不计算 P95。
      'cargoOverdueUntransportedTonnes',
      'cargoAverageWaitSeconds',
      'cargoP95WaitSeconds',
      'cargoHighPriorityCompletionRatio',
      'cargoPriorityWeightedCompletionRatio',
      'cargoExecutedTonneKm'
    ]
  },
  {
    key: 'task',
    title: '运输任务',
    description: '任务生命周期、装载水平与实际执行结果。',
    metricIds: [
      'taskTotalCount',
      'taskAssignedPendingCount',
      'taskInProgressCount',
      'taskCompletedCount',
      'taskCompletionRatio',
      // Phase 9A-3：响应、启动和整体 P95 分开显示，避免把不同等待阶段混成一个平均值。
      'taskAverageResponseSeconds',
      'taskAverageStartWaitSeconds',
      'taskP95ServiceWaitSeconds',
      // Phase 9C：Phase 9B-3 已就绪的交付指标必须进入主任务表直接展示。
      'taskOverdueCount',
      'taskOnTimeCompletionRatio',
      'taskAverageLoadRatio',
      'taskLowLoadCount',
      'taskEmptyPickupDistanceKm',
      'taskAverageEmptyPickupDistanceKm',
      'taskRouteEfficiencyRatio',
      'taskTonneKm',
      // Phase 8：任务层展示全部任务路段的累计排放与单位吨公里排放。
      'taskEmissionKg',
      'taskEmissionIntensity',
      'taskReassignmentCount'
    ]
  },
  {
    key: 'environment',
    title: '外部环境',
    description: '可复现场景、后端实际推进因子及节点装卸观察事实。',
    metricIds: [
      'environmentNetworkAverageSpeedKph',
      'environmentCongestionIndex',
      'environmentRoadPassabilityRatio',
      'environmentClosedRoadCount',
      'environmentAbnormalEventCount',
      'environmentWeatherRiskLevel',
      'environmentTravelTimeFactor',
      'environmentNodeAverageServiceSeconds',
      'environmentNodeThroughputTonnes',
      'environmentRoadRealtimeSpeedKph',
      'environmentEnergyFactor',
      'environmentDistanceFactor',
      'environmentNodeQueueLength'
    ]
  }
]);

const visibleObjectiveIds = computed(() => objectiveMetricIds.filter(id =>
  props.evaluationSource || showOrdinaryMetric(id, metricById(id))));
const displayedMetricGroups = computed(() => coreMetricGroups.map(group => ({
  ...group,
  metricIds: group.metricIds.filter(id => props.evaluationSource || showOrdinaryMetric(id, metricById(id)))
})).filter(group => props.evaluationSource || group.key === 'vehicle' || group.metricIds.length));
const activeMetricGroup = computed(() =>
  displayedMetricGroups.value.find(group => group.key === activeMetricGroupKey.value) || displayedMetricGroups.value[0]
);

/** Phase 7E：从同一快照提取 INVALID 指标，不在前端推断或改写后端诊断。 */
const invalidMetricDiagnostics = computed(() =>
  Object.values(snapshot.value?.metrics || {})
    .filter(metric => metric.status === 'INVALID')
);

/** Phase 7E-R：机器错误码保留原样，同时提供稳定中文解释；未知码也必须如实显示。 */
const evaluationWarnings = computed<EvaluationWarning[]>(() => {
  const current = snapshot.value;
  if (!current) return [];

  const warningCopy: Record<string, Omit<EvaluationWarning, 'key' | 'code' | 'details'>> = {
    EVALUATION_INVALID_FACT: {
      level: 'error',
      title: '评价事实无效',
      message: '部分指标依赖的事实违反可信性约束。本轮运输不一定失败，但对应评价值不能继续使用。'
    },
    EVALUATION_READY_METRIC_UNAVAILABLE: {
      level: 'error',
      title: '已就绪指标缺失',
      message: '按契约应当生成的指标没有形成有效值，需要检查本轮事实采集或指标计算。'
    },
    EVALUATION_FACT_COLLECTION_FAILED: {
      level: 'error',
      title: '评价事实采集失败',
      message: '评价层未能取得一致的本轮事实，当前快照不应作为运行结果依据。'
    },
    EVALUATION_HISTORY_PERSIST_FAILED: {
      level: 'warning',
      title: '评价历史保存失败',
      message: '本轮实时快照仍可查看，但该轮未进入历史、趋势和导出数据。'
    },
    TRANSPORT_PROGRESS_ASSIGNMENT_FAILED: {
      level: 'warning',
      title: '部分运输任务推进失败',
      message: '本轮其余任务仍继续推进，请结合失败任务数和后端日志定位具体任务。'
    }
  };

  const warnings = current.errorCodes.map((code): EvaluationWarning => {
    const known = warningCopy[code];
    const details = code === 'EVALUATION_INVALID_FACT'
      ? invalidMetricDiagnostics.value.map(metric =>
        `${metric.displayName}：${metric.reason || '评价事实无效'}`)
      : [];
    return {
      key: code,
      code,
      level: known?.level || 'warning',
      title: known?.title || '未分类运行警告',
      message: known?.message || '后端返回了尚未配置中文解释的机器错误码，请结合运行日志检查。',
      details
    };
  });

  // Phase 7E-R：防御旧快照未携带机器码的情况；只补展示，不在前端改写后端快照。
  if (invalidMetricDiagnostics.value.length
      && !current.errorCodes.includes('EVALUATION_INVALID_FACT')) {
    warnings.push({
      key: 'INVALID_METRIC_WITHOUT_ERROR_CODE',
      code: null,
      level: 'error',
      title: '发现无效评价指标',
      message: '快照包含无效指标，但没有对应机器错误码。',
      details: invalidMetricDiagnostics.value.map(metric =>
        `${metric.displayName}：${metric.reason || '评价事实无效'}`)
    });
  }

  const serviceConstraint = current.metrics?.waitingServiceCompliant;
  if (props.evaluationSource && serviceConstraint?.status === 'AVAILABLE'
      && serviceConstraint.value !== null
      && serviceConstraint.value < 0.5) {
    // Phase 9A-3：约束违反是业务告警，不伪装成评价系统错误，也不新增后端机器错误码。
    const cargoP95 = current.metrics?.cargoP95WaitSeconds;
    const taskP95 = current.metrics?.taskP95ServiceWaitSeconds;
    warnings.push({
      key: 'WAITING_SERVICE_CONSTRAINT_VIOLATED',
      code: null,
      level: 'warning',
      title: 'P95 服务等待超过阈值',
      message: `货物或任务的 P95 等待已超过 ${formatPlainNumber(current.thresholds.maxServiceWaitSeconds, 0)} s。`,
      details: [
        `货物 P95：${formatMetric(cargoP95 || null)}`,
        `任务 P95：${formatMetric(taskP95 || null)}`
      ]
    });
  }
  return warnings;
});

// Temporary presentation filter: keep the original snapshot and all diagnostics intact.
const displayedEvaluationWarnings = computed(() => evaluationWarningsForDisplay(evaluationWarnings.value));

/** Phase 9C：所选运行摘要来自持久化历史列表，不从当前 latest 推断。 */
const selectedHistorySummary = computed(() =>
  runSummaries.value.find(run => run.simulationRunId === selectedHistoryRunId.value) || null
);

/** Phase 9C：指标选择项取所选历史的最终快照，保留当时后端契约顺序。 */
const historyMetricOptions = computed(() => {
  const finalSnapshot = historySnapshots.value[historySnapshots.value.length - 1];
  const samples = historySnapshots.value.length ? historySnapshots.value : [snapshot.value];
  return Object.values(finalSnapshot?.metrics || snapshot.value?.metrics || {})
    .filter(metric => !FRONTEND_HIDDEN_METRIC_IDS.has(metric.metricId) && (props.evaluationSource
      || samples.some(sample => showOrdinaryMetric(metric.metricId, sample?.metrics?.[metric.metricId]))));
});

/** 历史运行对比同样应用前端排除项，避免已隐藏指标通过对比表再次出现。 */
const displayedComparisonMetrics = computed(() => {
  const c = comparison.value;
  if (!c) return [];
  const keepUnrecordedTerminal = props.evaluationSource || [c.leftFinalSnapshot, c.rightFinalSnapshot].some(s => s.contractVersion === '1.9');
  const rows = c.metrics.filter(m => !FRONTEND_HIDDEN_METRIC_IDS.has(m.metricId) && (props.evaluationSource
    || (m.metricId === 'terminalDeliveredTonnes' && keepUnrecordedTerminal)
    || (showOrdinaryMetric(m.metricId, c.leftFinalSnapshot.metrics[m.metricId])
      && showOrdinaryMetric(m.metricId, c.rightFinalSnapshot.metrics[m.metricId])))).map(m => {
    const incompatible = !canCompare(c.leftFinalSnapshot.contractVersion, c.rightFinalSnapshot.contractVersion, m.metricId)
      || (m.rightMinusLeft == null && m.leftStatus === 'AVAILABLE' && m.rightStatus === 'AVAILABLE' && m.unit !== 'boolean');
    return incompatible ? { ...m, incompatibilityReason: m.incompatibilityReason || '评价口径不兼容' } : m;
  });
  if (keepUnrecordedTerminal && !rows.some(m => m.metricId === 'terminalDeliveredTonnes')) {
    rows.push({ metricId: 'terminalDeliveredTonnes', displayName: '末端运输吨位', unit: 't', category: 'CARGO',
      leftStatus: 'NOT_AVAILABLE', rightStatus: 'NOT_AVAILABLE', leftValue: null, rightValue: null,
      rightMinusLeft: null, relativeChangeRatio: null, incompatibilityReason: '未记录' });
  }
  const order = (id: string) => objective(id) ? objectiveMetricIds.indexOf(id) : objectiveMetricIds.length;
  return rows.sort((a, b) => order(a.metricId) - order(b.metricId));
});

/** Phase 9C：页面限制展示最近 50 行，下载仍包含全部历史。 */
const displayedHistorySnapshots = computed(() =>
  historySnapshots.value.slice(-50).reverse()
);

const displayedTrendPoints = computed(() =>
  (trend.value?.points || []).filter(point => props.evaluationSource
    || showOrdinaryMetric(selectedTrendMetricId.value, point.metrics[selectedTrendMetricId.value])).slice(-50).reverse()
);

const selectedTrendMetricDefinition = computed(() =>
  historyMetricOptions.value.find(metric => metric.metricId === selectedTrendMetricId.value) || null
);

const selectedTrendMetricDisplayName = computed(() =>
  objectiveName(selectedTrendMetricId.value, selectedTrendMetricDefinition.value?.displayName || selectedTrendMetricId.value || '指标趋势')
);

const latestTrendMetricText = computed(() => {
  const points = trend.value?.points || [];
  for (let index = points.length - 1; index >= 0; index -= 1) {
    const metric = points[index].metrics[selectedTrendMetricId.value] || null;
    if (metric?.status === 'AVAILABLE' && metric.value !== null) return formatMetric(metric);
  }
  return '--';
});

async function refreshHistory(): Promise<void> {
  await withHistoryRead(async signal => {
    const runs = await (props.evaluationSource?.runs(signal) ?? fetchEvaluationRuns());
    if (signal.aborted) return;
    runSummaries.value = runs;
    const availableIds = new Set(runs.map(run => run.simulationRunId));
    const preferred = props.evaluationSource?.preferredRunId;
    const firstRun = preferred && availableIds.has(preferred) ? preferred : runs[0]?.simulationRunId || '';
    if (!availableIds.has(selectedHistoryRunId.value)) {
      selectedHistoryRunId.value = firstRun;
    }
    if (!availableIds.has(leftRunId.value)) {
      leftRunId.value = firstRun;
    }
    if (!availableIds.has(rightRunId.value) || rightRunId.value === leftRunId.value) {
      rightRunId.value = runs.find(run => run.simulationRunId !== leftRunId.value)?.simulationRunId || '';
    }
    if (selectedHistoryRunId.value) {
      await loadSelectedHistoryContent(signal);
    } else {
      historySnapshots.value = [];
      trend.value = null;
      comparison.value = null;
    }
  });
}

async function withHistoryRead(read: (signal: AbortSignal) => Promise<void>): Promise<void> {
  historyRequest?.abort();
  const request = new AbortController();
  historyRequest = request;
  historyLoading.value = true;
  historyError.value = '';
  try {
    await read(request.signal);
  } catch (error: unknown) {
    if (!request.signal.aborted) historyError.value = readErrorMessage(error);
  } finally {
    if (historyRequest === request) historyLoading.value = false;
  }
}

async function loadSelectedHistory(): Promise<void> {
  await withHistoryRead(loadSelectedHistoryContent);
}

async function loadSelectedHistoryContent(signal: AbortSignal): Promise<void> {
  const id = selectedHistoryRunId.value;
  if (!id) return;
  const history = await (props.evaluationSource?.history(id, signal) ?? fetchEvaluationHistory(id));
  if (signal.aborted || selectedHistoryRunId.value !== id) return;
  historySnapshots.value = history;
  const metricIds = new Set(historyMetricOptions.value.map(metric => metric.metricId));
  if (!metricIds.has(selectedTrendMetricId.value)) {
    selectedTrendMetricId.value = historyMetricOptions.value[0]?.metricId || '';
  }
  await loadSelectedTrendContent(signal);
}

async function loadSelectedTrend(): Promise<void> {
  await withHistoryRead(loadSelectedTrendContent);
}

async function loadSelectedTrendContent(signal: AbortSignal): Promise<void> {
  const id = selectedHistoryRunId.value, metric = selectedTrendMetricId.value;
  if (!id || !metric) {
    trend.value = null;
    return;
  }
  const result = await (props.evaluationSource?.trend(id, [metric], signal) ?? fetchEvaluationTrend(id, [metric]));
  if (!signal.aborted && id === selectedHistoryRunId.value && metric === selectedTrendMetricId.value) {
    trend.value = result;
    if (props.evaluationSource) runSummaries.value = runSummaries.value.map(run =>
      run.simulationRunId === id ? result.run : run);
  }
}

async function loadComparison(): Promise<void> {
  if (!leftRunId.value || !rightRunId.value || leftRunId.value === rightRunId.value) return;
  comparisonRequest?.abort();
  const request = new AbortController();
  comparisonRequest = request;
  const left = leftRunId.value, right = rightRunId.value;
  comparisonLoading.value = true;
  historyError.value = '';
  try {
    const result = await (props.evaluationSource?.compare(left, right, request.signal) ?? fetchEvaluationRunComparison(left, right));
    if (request.signal.aborted || left !== leftRunId.value || right !== rightRunId.value) return;
    comparison.value = result;
    const metricIds = new Set(displayedComparisonMetrics.value.map(metric => metric.metricId));
    if (!metricIds.has(selectedComparisonMetricId.value)) {
      selectedComparisonMetricId.value = displayedComparisonMetrics.value[0]?.metricId || '';
    }
  } catch (error: unknown) {
    if (!request.signal.aborted) {
      comparison.value = null;
      historyError.value = readErrorMessage(error);
    }
  } finally {
    if (comparisonRequest === request) comparisonLoading.value = false;
  }
}

async function exportHistory(format: 'csv' | 'json'): Promise<void> {
  if (props.evaluationSource || !selectedHistoryRunId.value) return;
  exporting.value = true;
  historyError.value = '';
  try {
    const blob = await downloadEvaluationHistory(selectedHistoryRunId.value, format);
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = `evaluation-${safeDownloadName(selectedHistoryRunId.value)}.${format}`;
    document.body.appendChild(anchor);
    anchor.click();
    anchor.remove();
    URL.revokeObjectURL(url);
  } catch (error: unknown) {
    historyError.value = readErrorMessage(error);
  } finally {
    exporting.value = false;
  }
}

/** Phase 6C：单请求互斥，慢请求期间不叠加第二次读取。 */
async function pollLatestEvaluationSnapshot(): Promise<void> {
  if (props.evaluationSource || props.sharedFeedState || polling.value) {
    return;
  }
  polling.value = true;
  activeRequest = new AbortController();
  try {
    const result = await fetchLatestEvaluationSnapshot(activeRequest.signal);
    networkError.value = '';
    lastSuccessfulReadAt.value = new Date();
    if (result.kind === 'empty') {
      // Phase 6C：404 也可能表示 reset，必须清除上一运行的陈旧快照。
      snapshot.value = null;
      waitingForSnapshot.value = true;
      return;
    }
    if (shouldAcceptEvaluationSnapshot(snapshot.value, result.snapshot)) {
      snapshot.value = result.snapshot;
      waitingForSnapshot.value = false;
    }
  } catch (error: unknown) {
    if (!isEvaluationRequestCanceled(error)) {
      networkError.value = readErrorMessage(error);
    }
  } finally {
    activeRequest = null;
    polling.value = false;
  }
}

/** Phase 6C：组件挂载即读取，卸载即停止，避免后台隐藏轮询。 */
onMounted(() => {
  if (!props.evaluationSource && !props.sharedFeedState) {
    void pollLatestEvaluationSnapshot();
    pollingTimer = window.setInterval(() => void pollLatestEvaluationSnapshot(), POLL_INTERVAL_MS);
  }
  // Phase 9C：历史只在进入页面时和用户主动刷新时查询，不跟随 1 秒 latest 轮询压数据库。
  void refreshHistory();
});

onUnmounted(() => {
  if (pollingTimer !== null) {
    window.clearInterval(pollingTimer);
    pollingTimer = null;
  }
  activeRequest?.abort();
  historyRequest?.abort();
  comparisonRequest?.abort();
});

function metricById(metricId: string): EvaluationMetricValue | null {
  return snapshot.value?.metrics?.[metricId] || null;
}

function formatMetric(metric: EvaluationMetricValue | null): string {
  if (metric && objective(metric.metricId)) return objectiveText(metric);
  if (!metric || metric.status !== 'AVAILABLE' || metric.value === null) {
    return '--';
  }
  if (metric.unit === 'ratio') {
    return formatRatio(metric.value);
  }
  if (metric.unit === 'boolean') {
    return metric.value >= 0.5 ? '满足' : '不满足';
  }
  const digits = ['vehicle', 'task', 'road', 'event'].includes(metric.unit) ? 0 : 2;
  return `${formatPlainNumber(metric.value, digits)} ${metric.unit}`;
}

function formatMetricValueOnly(metric: EvaluationMetricValue | null): string {
  if (!metric || metric.status !== 'AVAILABLE' || metric.value === null) return '--';
  if (objective(metric.metricId) && metric.unit === 't') return metric.value.toFixed(2);
  if (metric.unit === 'ratio') return formatPlainNumber(metric.value * 100, 2);
  if (metric.unit === 'boolean') return metric.value >= 0.5 ? '满足' : '不满足';
  const digits = ['vehicle', 'task', 'road', 'event'].includes(metric.unit) ? 0 : 2;
  return formatPlainNumber(metric.value, digits);
}

function metricUnitText(metric: EvaluationMetricValue | null): string {
  if (!metric) return '--';
  if (metric.unit === 'ratio') return '%';
  if (metric.unit === 'boolean') return '状态';
  return metric.unit;
}

function formatRatio(value: number): string {
  return `${formatPlainNumber(value * 100, 2)}%`;
}

function formatPlainNumber(value: number, maximumFractionDigits: number): string {
  return new Intl.NumberFormat('zh-CN', {
    minimumFractionDigits: 0,
    maximumFractionDigits
  }).format(value);
}

/** Phase 9C：历史和对比沿用实时指标格式，但必须尊重各自持久化状态。 */
function comparisonCell(metric: EvaluationMetricComparison, side: 'left' | 'right') {
  const snapshot = side === 'left' ? comparison.value?.leftFinalSnapshot : comparison.value?.rightFinalSnapshot;
  if (objective(metric.metricId)) return objectiveText(snapshot?.metrics[metric.metricId], snapshot?.contractVersion);
  return side === 'left'
    ? formatComparisonMetric(metric.leftValue, metric.leftStatus, metric.leftUnit ?? metric.unit)
    : formatComparisonMetric(metric.rightValue, metric.rightStatus, metric.rightUnit ?? metric.unit);
}

function formatComparisonMetric(
  value: number | null,
  status: EvaluationMetricValueStatus,
  unit: string
): string {
  if (status !== 'AVAILABLE' || value === null) return metricStatusLabel(status);
  if (unit === 'ratio') return formatRatio(value);
  if (unit === 'boolean') return value >= 0.5 ? '满足' : '不满足';
  const digits = ['vehicle', 'task', 'road', 'event', 'count'].includes(unit) ? 0 : 2;
  return `${formatPlainNumber(value, digits)} ${unit}`;
}

function formatComparisonDelta(delta: number | null, unit: string): string {
  if (delta === null) return '--';
  const prefix = delta > 0 ? '+' : '';
  if (unit === 'ratio') return `${prefix}${formatPlainNumber(delta * 100, 2)} 个百分点`;
  return `${prefix}${formatPlainNumber(delta, 2)} ${unit}`;
}

function metricStatusLabel(status: EvaluationMetricValueStatus): string {
  return ({
    AVAILABLE: '可用',
    NOT_AVAILABLE: '暂不可用',
    NOT_SUPPORTED: '不支持',
    NOT_APPLICABLE: '不适用',
    INVALID: '无效'
  })[status];
}

function snapshotStatusLabel(status: EvaluationSnapshot['snapshotStatus']): string {
  return ({ COMPLETE: '完整', PARTIAL: '部分完成', FAILED: '失败' })[status];
}

function formatSimTime(value: string): string {
  return value ? value.replace('T', ' ') : '--';
}

function runLabel(run: WorkspaceEvaluationRun): string {
  const kind = props.evaluationSource ? '数据沙箱' : run.runKind === 'DISPATCH_COMPARISON' ? '对比实验' : '普通仿真';
  return `${kind}｜${run.simulationRunId}｜loop ${run.lastLoopIndex}`;
}

function safeDownloadName(runId: string): string {
  return runId.replace(/[^a-zA-Z0-9._-]/g, '_') || 'unknown';
}

function metricStatusText(metric: EvaluationMetricValue | null): string {
  if (!metric) return '字段缺失';
  return metricStatusLabel(metric.status);
}

function metricRowClass(metric: EvaluationMetricValue | null): string {
  return `evaluation-metric-row--${(metric?.status || 'MISSING').toLowerCase().replace('_', '-')}`;
}

function metricObjectiveClass(metric: EvaluationMetricValue | null): string {
  return `evaluation-objective-card--${(metric?.status || 'MISSING').toLowerCase().replace('_', '-')}`;
}

function hasLongMetricReason(metric: EvaluationMetricValue | null): boolean {
  return Boolean(metric?.reason && metric.reason.length > 56);
}

function warningLevelText(level: EvaluationWarningLevel): string {
  return level === 'error' ? '异常' : '警告';
}

function metricStatusClass(metric: EvaluationMetricValue | null): string {
  return `evaluation-metric-state--${(metric?.status || 'MISSING').toLowerCase().replace('_', '-')}`;
}

const snapshotStatusText = computed(() => ({
  COMPLETE: '完整',
  PARTIAL: '部分完成',
  FAILED: '失败'
}[snapshot.value?.snapshotStatus || 'FAILED']));

const snapshotStatusClass = computed(() =>
  `evaluation-status-badge--${(snapshot.value?.snapshotStatus || 'FAILED').toLowerCase()}`
);

const runKindText = computed(() =>
  props.evaluationSource ? '沙箱实验' : snapshot.value?.runKind === 'DISPATCH_COMPARISON' ? '调度对比实验' : '普通仿真'
);

const formattedSimTime = computed(() => {
  const value = snapshot.value?.simTime;
  return value ? value.replace('T', ' ') : '--';
});

const serviceConstraintText = computed(() => {
  const metric = metricById('waitingServiceCompliant');
  if (!metric || metric.status !== 'AVAILABLE' || metric.value === null) return metricStatusText(metric);
  return metric.value >= 0.5 ? '满足约束' : '超过阈值';
});

const serviceConstraintClass = computed(() => {
  const metric = metricById('waitingServiceCompliant');
  if (!metric || metric.status !== 'AVAILABLE' || metric.value === null) {
    return 'evaluation-service-constraint--unknown';
  }
  return metric.value >= 0.5
    ? 'evaluation-service-constraint--ok'
    : 'evaluation-service-constraint--warning';
});

const connectionText = computed(() => {
  if (networkError.value) return '连接异常';
  if (polling.value && !snapshot.value) return '正在读取';
  if (waitingForSnapshot.value) return '等待快照';
  if (props.evaluationSource) return polling.value ? '正在读取' : '已提交记录';
  return '动态更新中';
});

const connectionClass = computed(() => ({
  'evaluation-connection--error': Boolean(networkError.value),
  'evaluation-connection--waiting': waitingForSnapshot.value && !networkError.value
}));

const lastSuccessfulReadText = computed(() =>
  lastSuccessfulReadAt.value?.toLocaleTimeString('zh-CN', { hour12: false }) || '--'
);

/** Phase 9C：完整汇总四类对象指标；全局目标与服务约束已在顶部单独展示。 */
const deferredSummaries = computed(() => {
  const allMetrics = Object.values(snapshot.value?.metrics || {})
    .filter(metric => !FRONTEND_HIDDEN_METRIC_IDS.has(metric.metricId));
  return [
    summarizeDeferred('vehicle', '车辆评价', allMetrics.filter(metric => metric.category === 'VEHICLE')),
    summarizeDeferred('cargo', '货物评价', allMetrics.filter(metric => metric.category === 'CARGO')),
    summarizeDeferred('task', '任务评价', allMetrics.filter(metric => metric.category === 'TASK')),
    summarizeDeferred('environment', '外部环境', allMetrics.filter(metric => metric.category === 'ENVIRONMENT'))
  ];
});

function groupSummary(key: string) {
  return deferredSummaries.value.find(summary => summary.key === key)
    || { key, title: key, available: 0, pending: 0, unsupported: 0, notApplicable: 0, invalid: 0, total: 0, reason: '' };
}

const activeMetricGroupSummary = computed(() => groupSummary(activeMetricGroup.value.key));

function summarizeDeferred(key: string, title: string, metrics: EvaluationMetricValue[]) {
  const available = metrics.filter(metric => metric.status === 'AVAILABLE').length;
  const pending = metrics.filter(metric => metric.status === 'NOT_AVAILABLE').length;
  const unsupported = metrics.filter(metric => metric.status === 'NOT_SUPPORTED').length;
  const notApplicable = metrics.filter(metric => metric.status === 'NOT_APPLICABLE').length;
  const invalid = metrics.filter(metric => metric.status === 'INVALID').length;
  // Phase 7E-R：详情优先暴露真实异常，其次是待接入事实；明确不支持不再伪装成开发缺口。
  const reason = metrics.find(metric => metric.status === 'INVALID')?.reason
    || metrics.find(metric => metric.status === 'NOT_AVAILABLE')?.reason
    || metrics.find(metric => metric.status === 'NOT_SUPPORTED')?.reason
    || (metrics.length ? '本轮事实已可用' : '快照中没有对应字段');
  return { key, title, available, pending, unsupported, notApplicable, invalid, total: metrics.length, reason };
}

function readErrorMessage(error: unknown): string {
  if (error && typeof error === 'object') {
    const candidate = error as {
      message?: string;
      response?: { data?: { message?: string } };
    };
    return candidate.response?.data?.message || candidate.message || '评价快照读取失败';
  }
  return '评价快照读取失败';
}
</script>

<style scoped>
/* Phase 6C：样式完全限定在独立评价页面，不覆盖地图、路线、图标或动画类。 */
.evaluation-dashboard-shell {
  position: fixed;
  inset: 60px 0 0;
  z-index: 3200;
  overflow: hidden;
  background: #f4f7fb;
  color: #263445;
}

.evaluation-dashboard {
  height: 100%;
  overflow-y: auto;
  padding: 22px clamp(16px, 3vw, 42px) 28px;
  box-sizing: border-box;
}

.evaluation-topbar,
.evaluation-run-heading,
.evaluation-section-heading,
.evaluation-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 18px;
}

.evaluation-topbar h2,
.evaluation-section h3,
.evaluation-empty-state h3 {
  margin: 0;
}

.evaluation-topbar p,
.evaluation-section-heading p,
.evaluation-empty-state p {
  margin: 5px 0 0;
  color: #718096;
}

.evaluation-eyebrow,
.evaluation-label {
  color: #337ecc;
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.12em;
}

.evaluation-topbar-actions,
.evaluation-thresholds {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.evaluation-connection {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: #3e8e64;
  font-size: 13px;
}

.evaluation-connection i {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #50b47b;
  box-shadow: 0 0 0 4px rgba(80, 180, 123, 0.14);
}

.evaluation-connection--waiting { color: #b17b19; }
.evaluation-connection--waiting i { background: #d9a441; box-shadow: 0 0 0 4px rgba(217, 164, 65, 0.14); }
.evaluation-connection--error { color: #c45656; }
.evaluation-connection--error i { background: #d85b5b; box-shadow: 0 0 0 4px rgba(216, 91, 91, 0.14); }

.evaluation-alert,
.evaluation-run-summary,
.evaluation-section,
.evaluation-empty-state {
  margin-top: 18px;
  border: 1px solid #e0e8f2;
  border-radius: 14px;
  background: #fff;
}

.evaluation-alert { padding: 12px 16px; }
.evaluation-alert--error { border-color: #f3c5c5; background: #fff5f5; color: #b94b4b; }
.evaluation-run-summary,
.evaluation-section { padding: 20px; }

.evaluation-run-heading strong {
  display: block;
  max-width: 650px;
  margin-top: 5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.evaluation-status-badge {
  padding: 5px 11px;
  border-radius: 999px;
  background: #edf7f1;
  color: #38845b;
  font-size: 12px;
  font-weight: 700;
}

.evaluation-status-badge--partial { background: #fff7e6; color: #a86d0c; }
.evaluation-status-badge--failed { background: #fff0f0; color: #bd4545; }

.evaluation-meta-grid {
  display: grid;
  grid-template-columns: repeat(6, minmax(110px, 1fr));
  gap: 12px;
  margin-top: 18px;
}

.evaluation-meta-grid div {
  padding: 12px;
  border-radius: 9px;
  background: #f6f8fb;
}

.evaluation-meta-grid span,
.evaluation-objective-card > span,
.evaluation-deferred-card > span {
  display: block;
  color: #7b8798;
  font-size: 12px;
}

.evaluation-meta-grid strong { display: block; margin-top: 6px; }
.evaluation-thresholds { margin-top: 14px; color: #64748b; font-size: 12px; }
.evaluation-thresholds span { padding: 5px 8px; border-radius: 6px; background: #f1f5f9; }
/* Phase 7E-R：运行警告使用独立卡片承载严重程度、机器码和可展开诊断。 */
.evaluation-warning-stack {
  display: grid;
  gap: 9px;
  margin-top: 14px;
}

.evaluation-warning {
  padding: 11px 13px;
  border: 1px solid #f0d5a4;
  border-left: 4px solid #d9a441;
  border-radius: 9px;
  background: #fffbf2;
  color: #76541c;
}

.evaluation-warning--error {
  border-color: #f1c5c5;
  border-left-color: #d85b5b;
  background: #fff6f6;
  color: #8f3535;
}

.evaluation-warning-heading {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.evaluation-warning-heading > span {
  padding: 2px 7px;
  border-radius: 999px;
  background: rgba(217, 164, 65, 0.16);
  font-size: 11px;
  font-weight: 700;
}

.evaluation-warning--error .evaluation-warning-heading > span {
  background: rgba(216, 91, 91, 0.13);
}

.evaluation-warning-heading code {
  color: inherit;
  font-size: 11px;
  opacity: 0.72;
}

.evaluation-warning p {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.55;
}

.evaluation-warning-details,
.evaluation-metric-reason-details {
  margin-top: 7px;
  font-size: 12px;
}

.evaluation-warning-details summary,
.evaluation-metric-reason-details summary {
  width: fit-content;
  cursor: pointer;
  font-weight: 600;
  user-select: none;
}

.evaluation-warning-details ul {
  margin: 7px 0 0;
  padding-left: 18px;
}

.evaluation-warning-details li {
  margin-top: 4px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.evaluation-objective-grid,
.evaluation-deferred-grid {
  display: grid;
  gap: 12px;
  margin-top: 16px;
}

[data-change] { display: block; color: #52677e; }
[data-change="改善"] { color: #16754b; }
[data-change="恶化"] { color: #b63737; }
.evaluation-objective-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }

.evaluation-section-kicker {
  display: block;
  margin-bottom: 5px;
  color: #337ecc;
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.14em;
}

.evaluation-objective-card,
.evaluation-deferred-card {
  min-width: 0;
  padding: 16px;
  border: 1px solid #e8edf3;
  border-radius: 10px;
  background: #fbfcfe;
}

.evaluation-objective-card {
  position: relative;
  overflow: hidden;
  padding: 17px 17px 14px;
  background: #fbfcfe;
}

.evaluation-objective-card::before {
  position: absolute;
  top: 0;
  right: 0;
  left: 0;
  height: 3px;
  background: #409eff;
  content: '';
}

.evaluation-objective-head,
.evaluation-objective-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.evaluation-objective-head > span,
.evaluation-objective-foot > span {
  color: #718096;
  font-size: 11px;
}

.evaluation-objective-head small {
  padding: 3px 7px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 700;
}

.evaluation-objective-card > strong {
  margin: 16px 0 3px;
  color: #194d7e;
  overflow-wrap: anywhere;
  font-size: clamp(24px, 2.2vw, 32px);
  font-variant-numeric: tabular-nums;
}

.evaluation-objective-card > p {
  min-height: 38px;
  margin: 0;
  color: #516274;
  font-size: 13px;
  line-height: 1.45;
}

.evaluation-objective-foot {
  margin-top: 15px;
  padding-top: 11px;
  border-top: 1px solid #e5edf5;
}

.evaluation-objective-foot > strong {
  margin: 0;
  color: #438460;
  font-size: 11px;
}

.evaluation-objective-card--not-available::before,
.evaluation-objective-card--not-supported::before,
.evaluation-objective-card--not-applicable::before,
.evaluation-objective-card--missing::before { background: #a9b6c4; }

.evaluation-objective-card--invalid::before { background: #d85b5b; }

.evaluation-service-constraint {
  display: grid;
  grid-template-columns: minmax(260px, 1.1fr) minmax(360px, 1fr);
  align-items: center;
  gap: 22px;
  margin-top: 14px;
  padding: 16px 18px;
  border: 1px solid #dce7f1;
  border-radius: 11px;
  background: #f7fafc;
}

.evaluation-service-main,
.evaluation-service-values {
  display: flex;
  align-items: center;
  gap: 14px;
}

.evaluation-service-icon {
  display: grid;
  flex: 0 0 48px;
  width: 48px;
  height: 48px;
  place-items: center;
  border-radius: 13px;
  background: #e8f3ff;
  color: #337ecc;
  font-size: 13px;
  font-weight: 800;
}

.evaluation-service-main > div > span,
.evaluation-service-values span {
  display: block;
  color: #718096;
  font-size: 11px;
}

.evaluation-service-main > div > strong {
  display: block;
  margin: 3px 0;
  color: #2d4661;
  font-size: 18px;
}

.evaluation-service-main small {
  display: block;
  color: #8290a1;
  font-size: 11px;
  line-height: 1.45;
}

.evaluation-service-values {
  justify-content: flex-end;
}

.evaluation-service-values > div {
  min-width: 100px;
  padding-left: 14px;
  border-left: 1px solid #dce5ee;
}

.evaluation-service-values strong {
  display: block;
  margin-top: 4px;
  color: #2d4661;
  font-size: 15px;
  font-variant-numeric: tabular-nums;
}

.evaluation-service-constraint--ok {
  border-color: #cfe9da;
  background: #f5fbf7;
}

.evaluation-service-constraint--ok .evaluation-service-icon {
  background: #dff3e7;
  color: #38845b;
}

.evaluation-service-constraint--warning {
  border-color: #edcf94;
  background: #fff9ec;
}

.evaluation-service-constraint--warning .evaluation-service-icon {
  background: #f9e9c7;
  color: #a26709;
}

.evaluation-service-constraint--warning .evaluation-service-main > div > strong { color: #a26709; }

.evaluation-domain-layout {
  display: grid;
  grid-template-columns: 190px minmax(0, 1fr);
  gap: 16px;
  margin-top: 16px;
}

.evaluation-domain-tabs {
  display: grid;
  align-content: start;
  gap: 8px;
}

.evaluation-domain-tabs button {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 3px 8px;
  width: 100%;
  padding: 12px 13px;
  border: 1px solid #e1e8f0;
  border-radius: 9px;
  background: #f8fafc;
  color: #536579;
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: border-color 0.16s ease, background-color 0.16s ease, box-shadow 0.16s ease;
}

.evaluation-domain-tabs button:hover {
  border-color: #b7d7f7;
  background: #f2f8fe;
}

.evaluation-domain-tabs button.active {
  border-color: #7eb8ef;
  background: #edf6ff;
  box-shadow: inset 3px 0 0 #409eff;
  color: #245e93;
}

.evaluation-domain-tabs button > span { font-size: 13px; font-weight: 600; }
.evaluation-domain-tabs button > strong { font-size: 14px; font-variant-numeric: tabular-nums; }
.evaluation-domain-tabs button > small { grid-column: 1 / -1; color: #8997a7; font-size: 10px; }

.evaluation-domain-content {
  min-width: 0;
  padding: 15px;
  border: 1px solid #e3eaf2;
  border-radius: 11px;
  background: #fbfcfe;
}

.evaluation-domain-content-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.evaluation-domain-content-head h4 { margin: 0; color: #2d4661; font-size: 16px; }
.evaluation-domain-content-head p { margin: 4px 0 0; color: #78879a; font-size: 12px; }

.evaluation-domain-statuses {
  display: flex;
  justify-content: flex-end;
  gap: 6px;
  flex-wrap: wrap;
}

.evaluation-domain-statuses span {
  padding: 3px 7px;
  border-radius: 999px;
  background: #eef2f6;
  color: #64748b;
  font-size: 10px;
}

.evaluation-domain-statuses .is-invalid { background: #fff0f0; color: #bd4545; }

details.evaluation-domain-details { margin-top: 16px; }
.evaluation-domain-details > summary { width: fit-content; cursor: pointer; color: #64748b; font-size: 12px; font-weight: 600; user-select: none; }

.evaluation-objective-card strong,
.evaluation-deferred-card strong {
  display: block;
  margin: 8px 0;
  color: #1f3652;
  font-size: 24px;
}

.evaluation-deferred-card small {
  display: block;
  overflow: hidden;
  color: #718096;
  font-size: 11px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.evaluation-metric-table {
  margin-top: 15px;
  overflow: hidden;
  border: 1px solid #e6ecf3;
  border-radius: 10px;
  background: #fff;
}

.evaluation-metric-row {
  display: grid;
  grid-template-columns: minmax(190px, 1.25fr) minmax(105px, 0.65fr) minmax(90px, 0.45fr) minmax(240px, 1.7fr);
  align-items: center;
  gap: 16px;
  min-height: 42px;
  padding: 8px 14px;
  border-top: 1px solid #edf1f5;
  box-sizing: border-box;
  font-size: 13px;
  transition: background-color 0.16s ease;
}

.evaluation-metric-row:first-child { border-top: 0; }
.evaluation-metric-row:not(.evaluation-metric-row--head):nth-child(odd) { background: #fafbfd; }
.evaluation-metric-row:not(.evaluation-metric-row--head):hover { background: #f3f7fb; }
.evaluation-metric-row--invalid { background: #fff8f8 !important; }
.evaluation-metric-row--not-supported { background: #f8fafc !important; }

.evaluation-metric-row--head {
  min-height: 36px;
  background: #edf3f8;
  color: #64748b;
  font-size: 12px;
  font-weight: 600;
}

.evaluation-metric-name { color: #34465a; }
.evaluation-metric-value { color: #1f3652; font-variant-numeric: tabular-nums; }
.evaluation-metric-unit { color: #718096; font-size: 12px; }
.evaluation-metric-state { min-width: 0; }

.evaluation-metric-status-pill {
  display: inline-flex;
  align-items: center;
  min-width: 52px;
  justify-content: center;
  padding: 3px 8px;
  border-radius: 999px;
  background: #edf7f1;
  color: #438460;
  font-size: 11px;
  font-weight: 700;
  white-space: nowrap;
}

.evaluation-metric-state--not-available {
  background: #fff7e6;
  color: #a2731d;
}

.evaluation-metric-state--not-supported {
  background: #eef2f6;
  color: #64748b;
}

.evaluation-metric-state--not-applicable {
  background: #f4f0fa;
  color: #795b9f;
}

.evaluation-metric-state--invalid,
.evaluation-metric-state--missing {
  background: #fff0f0;
  color: #bd4545;
}

.evaluation-metric-reason,
.evaluation-metric-reason-details small {
  display: block;
  margin-top: 5px;
  color: #8994a3;
  font-size: 11px;
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.evaluation-metric-reason-details {
  color: #64748b;
}

.evaluation-deferred-grid { grid-template-columns: minmax(0, 1fr); }
.evaluation-contract-details { margin-top: 14px; color: #64748b; font-size: 12px; }
.evaluation-contract-details > summary { width: fit-content; cursor: pointer; font-weight: 600; user-select: none; }
.evaluation-deferred-card strong { font-size: 19px; }
.evaluation-deferred-counts { display: flex; gap: 6px; flex-wrap: wrap; margin: 0 0 8px; }
.evaluation-deferred-counts span {
  padding: 3px 7px;
  border-radius: 6px;
  background: #eef3f8;
  color: #66778a;
  font-size: 11px;
}

/* Phase 9C：历史、趋势和对比样式全部限定在评价面板，不复用地图或车辆动画类。 */
.evaluation-history-controls,
.evaluation-comparison-controls {
  display: grid;
  grid-template-columns: minmax(240px, 1fr) minmax(240px, 1fr) auto;
  align-items: end;
  gap: 12px;
  margin-top: 16px;
}

.evaluation-history-controls label,
.evaluation-comparison-controls label {
  display: grid;
  gap: 6px;
  min-width: 0;
  color: #64748b;
  font-size: 12px;
}

.evaluation-history-controls select,
.evaluation-comparison-controls select {
  width: 100%;
  min-height: 34px;
  padding: 6px 9px;
  border: 1px solid #d9e2ec;
  border-radius: 7px;
  background: #fff;
  color: #334155;
}

.evaluation-history-actions,
.evaluation-history-summary {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.evaluation-history-summary {
  margin-top: 12px;
  color: #64748b;
  font-size: 12px;
}

.evaluation-history-summary span {
  padding: 4px 8px;
  border-radius: 6px;
  background: #f1f5f9;
}

.evaluation-history-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 16px;
  margin-top: 18px;
}

.evaluation-history-grid h4 {
  margin: 0 0 8px;
  color: #34465a;
}

.evaluation-compact-table,
.evaluation-comparison-table {
  max-height: 420px;
  overflow: auto;
  border: 1px solid #e6ecf3;
  border-radius: 9px;
}

.evaluation-compact-row,
.evaluation-comparison-row {
  display: grid;
  grid-template-columns: 70px 80px minmax(150px, 1fr) minmax(110px, 0.8fr);
  gap: 10px;
  padding: 8px 10px;
  border-top: 1px solid #edf1f5;
  font-size: 12px;
}

.evaluation-comparison-row {
  grid-template-columns: minmax(180px, 1.3fr) repeat(4, minmax(120px, 1fr));
}

.evaluation-compact-row:first-child,
.evaluation-comparison-row:first-child { border-top: 0; }
.evaluation-compact-row--head,
.evaluation-comparison-row--head {
  position: sticky;
  top: 0;
  z-index: 1;
  background: #edf3f8;
  color: #64748b;
  font-weight: 600;
}

.evaluation-comparison-controls { margin-top: 22px; }
.evaluation-comparison-table { margin-top: 12px; }
.evaluation-history-empty { margin-top: 16px; color: #8793a3; font-size: 13px; }

.evaluation-trend-column { min-width: 0; }

.evaluation-analysis-heading,
.evaluation-comparison-analysis-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}

.evaluation-analysis-heading h4,
.evaluation-comparison-analysis-head h4 { margin: 0; }
.evaluation-analysis-heading p,
.evaluation-comparison-analysis-head p { margin: 4px 0 0; color: #718096; font-size: 12px; }
.evaluation-analysis-heading > span { color: #718096; font-size: 11px; }

.evaluation-raw-trend-details {
  margin-top: 10px;
  color: #64748b;
  font-size: 12px;
}

.evaluation-raw-trend-details summary {
  width: fit-content;
  cursor: pointer;
  font-weight: 600;
  user-select: none;
}

.evaluation-raw-trend-details .evaluation-compact-table { margin-top: 9px; }

.evaluation-snapshot-details { color: #64748b; font-size: 12px; }
.evaluation-snapshot-details > summary { width: fit-content; cursor: pointer; font-weight: 600; user-select: none; }
.evaluation-snapshot-details .evaluation-compact-table { margin-top: 9px; }

.evaluation-comparison-analysis {
  margin-top: 16px;
  padding: 16px;
  border: 1px solid #e3eaf2;
  border-radius: 10px;
  background: #fbfcfe;
}

.evaluation-comparison-analysis-head label {
  display: grid;
  gap: 5px;
  min-width: min(340px, 45vw);
  color: #64748b;
  font-size: 11px;
}

.evaluation-comparison-analysis-head select {
  min-height: 34px;
  padding: 6px 9px;
  border: 1px solid #d9e2ec;
  border-radius: 7px;
  background: #fff;
  color: #334155;
}

.evaluation-empty-state {
  padding: 70px 20px;
  text-align: center;
}

.evaluation-empty-icon { color: #409eff; font-size: 44px; line-height: 1; }
.evaluation-footer { margin-top: 18px; color: #8793a3; font-size: 11px; }

@media (max-width: 1100px) {
  .evaluation-meta-grid { grid-template-columns: repeat(3, minmax(110px, 1fr)); }
  .evaluation-objective-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .evaluation-service-constraint { grid-template-columns: 1fr; }
  .evaluation-service-values { justify-content: flex-start; }
  .evaluation-domain-layout { grid-template-columns: 1fr; }
  .evaluation-domain-tabs { grid-template-columns: repeat(4, minmax(0, 1fr)); }
  .evaluation-history-grid { grid-template-columns: 1fr; }
}

@media (max-width: 720px) {
  .evaluation-topbar,
  .evaluation-run-heading,
  .evaluation-section-heading,
  .evaluation-footer { align-items: flex-start; flex-direction: column; }
  .evaluation-meta-grid,
  .evaluation-objective-grid,
  .evaluation-deferred-grid { grid-template-columns: 1fr; }
  .evaluation-history-controls,
  .evaluation-comparison-controls { grid-template-columns: 1fr; }
  .evaluation-service-values { align-items: stretch; flex-direction: column; }
  .evaluation-service-values > div { padding: 8px 0 0; border-top: 1px solid #dce5ee; border-left: 0; }
  .evaluation-domain-tabs { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .evaluation-domain-content-head { flex-direction: column; }
  .evaluation-domain-statuses { justify-content: flex-start; }
  .evaluation-metric-row { grid-template-columns: 1fr; gap: 7px; padding: 12px; }
  .evaluation-metric-row--head { display: none; }
  .evaluation-metric-row > [data-label]::before {
    display: block;
    margin-bottom: 3px;
    color: #8994a3;
    content: attr(data-label);
    font-size: 10px;
    font-weight: 400;
  }
  .evaluation-metric-value { font-size: 16px; }
  .evaluation-compact-row { min-width: 620px; }
  .evaluation-comparison-row { min-width: 760px; }
  .evaluation-analysis-heading,
  .evaluation-comparison-analysis-head { flex-direction: column; }
  .evaluation-comparison-analysis-head label { width: 100%; min-width: 0; }
}
</style>
