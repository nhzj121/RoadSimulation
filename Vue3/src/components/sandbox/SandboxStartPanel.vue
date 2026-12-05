<template>
  <section class="start-panel sandbox-card">
    <div class="start-heading"><span class="start-mark" aria-hidden="true">→</span><div><h3>准备并运行已发布版本</h3><p>不会执行未发布的草稿；每次新运行均重新准备沙箱业务数据，沿用该版本种子。历史版本与账本保留。</p></div></div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <p v-if="pending" class="pending-note">请求结果待核对：{{ pending.clientRequestId }} · {{ pending.runSpecKey }} / Revision {{ pending.revision }}。不会自动重试或生成新请求。</p>
    <div class="start-actions">
    <el-button v-if="pending" :disabled="busy" @click="resolvePending">核对启动请求</el-button>
    <el-button v-if="pending && confirmedAbsent" :disabled="busy || ordinaryBusy" @click="retrySameRequest">使用同一请求标识重新提交</el-button>
    <el-button type="primary" :disabled="!enabled || !revision || pausedDispatch || busy || !!pending || storageBlocked || ordinaryBusy" @click="openConfirmation">准备并运行</el-button>
    <router-link to="/sandbox/tasks">查看沙箱任务与进度</router-link>
    </div>
    <p v-if="pausedDispatch" class="disabled-hint" role="status">{{ pausedDispatchMessage }}</p>
    <p v-else-if="!enabled" class="disabled-hint">有未保存/未发布修改、绑定失效或后台不可用。请完成发布，或明确加载已发布版本后再运行。</p>
    <p v-if="ordinaryBusy" class="disabled-hint" role="status">{{ navigationMessage(navigationState.reason) }}</p>
    <el-dialog v-model="confirmation" title="确认准备并运行" width="650px" class="sandbox-start-dialog">
      <template v-if="confirmedRevision">
        <div class="confirmation-facts">
        <p>运行规格：{{ confirmedRevision.runSpecKey }} / Revision {{ confirmedRevision.revision }}</p>
        <p>场景：{{ confirmedRevision.specification.scenario.scenarioKey }} / Revision {{ confirmedRevision.specification.scenario.revision }}</p>
        <p>根种子：{{ confirmedRevision.specification.random.rootSeed }}；轮次：{{ confirmedRevision.specification.simulationClock.totalLoops }}；调度：{{ dispatchLabel(confirmedRevision.specification.dispatch) }}</p>
        <p>天气：{{ confirmedRevision.specification.weather.sourceMode }}；自动事件：{{ confirmedRevision.specification.events.enabled && confirmedRevision.specification.events.autoEnabled ? '启用' : '关闭' }}</p>
        <p>未设置覆盖的加工链采用 1 倍、1 批。</p>
        <p v-for="row in confirmedRevision.specification.demand.chainOverrides" :key="row.chainId">
          加工链 {{ row.chainId }} · 需求 {{ row.quantityMultiplier }} 倍 · 每个生成轮次 {{ row.batchesPerGeneration }} 批
        </p>
        </div>
        <p class="confirmation-hint">实际故障维修/救援/换车时间由breakdownPolicy决定，不等同于通用故障持续时间字段。</p>
        <details><summary>实际故障策略</summary><pre>{{ confirmedRevision.specification.events.breakdownPolicy }}</pre></details>
        <p class="confirmation-warning">将重建vehicle_scheduler_sandbox业务表。普通仿真数据不变。<template v-if="confirmedRevision.specification.dispatch.strategy === 'GLOBAL_OPTIMIZATION'">准备或搜索时可请求取消。正在执行的仿真会在完整轮次边界停止。</template><template v-else>准备和核验收尾期间不能取消。运行中只能在完整轮次边界安全取消。</template>关闭页面不停止后台任务。</p>
      </template>
      <template #footer><el-button @click="confirmation = false">返回</el-button><el-button type="primary" :disabled="busy || !enabled || pausedDispatch || ordinaryBusy" @click="confirmStart">确认准备并运行</el-button></template>
    </el-dialog>
  </section>
</template>
<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { SandboxRunRevision, SandboxStartRequest } from '../../types/sandbox'
import { sandboxApi, SandboxApiError } from '../../api/sandbox'
import { pendingStartKey, parsePendingStart } from '../../sandbox/execution'
import { dispatchLabel, isPausedDispatchProfile, pausedDispatchMessage } from '../../sandbox/authoring'
import { beginNavigationOperation, navigationMessage, navigationState } from '../../navigation/modeNavigation'
const props = defineProps<{revision: SandboxRunRevision | null; enabled: boolean}>()
const router = useRouter(), busy = ref(false), error = ref(''), pending = ref<SandboxStartRequest | null>(null)
const confirmation = ref(false), confirmedRevision = ref<SandboxRunRevision | null>(null), confirmedAbsent = ref(false), storageBlocked = ref(false)
const pausedDispatch = computed(() => isPausedDispatchProfile(props.revision?.specification.dispatch.algorithmProfileId))
const ordinaryBusy = computed(() => navigationState.confirmed
  && ['ORDINARY_RUNNING', 'ORDINARY_TRANSITION_BUSY', 'COMPARISON_ACTIVE'].includes(navigationState.reason))
function failure(value: unknown) { error.value = value instanceof SandboxApiError ? `${value.code}：启动状态未确认。请核对请求或任务，不自动重试。` : (value as Error).message }
function retain(request: SandboxStartRequest) { localStorage.setItem(pendingStartKey, JSON.stringify(request)); pending.value = request; confirmedAbsent.value = false }
async function submitPending() {
  if (!pending.value || busy.value) return
  busy.value = true; error.value = ''; confirmedAbsent.value = false
  const releaseNavigation = beginNavigationOperation('SANDBOX_START_UNCONFIRMED')
  try {
    const request = {...pending.value}; const receipt = await sandboxApi.start(request)
    if (receipt.clientRequestId !== request.clientRequestId || receipt.runSpecKey !== request.runSpecKey || receipt.revision !== request.revision) throw new Error('启动回执与请求不匹配，需人工核对')
    localStorage.removeItem(pendingStartKey); pending.value = null; confirmation.value = false
    await router.push(`/sandbox/jobs/${receipt.jobId}`)
  } catch (value) {
    if (value instanceof SandboxApiError && value.code === 'OPTIMIZATION_PROFILE_PAUSED') {
      localStorage.removeItem(pendingStartKey); pending.value = null; confirmation.value = false
      error.value = pausedDispatchMessage
    } else failure(value)
  } finally { busy.value = false; releaseNavigation() }
}
async function openConfirmation() {
  const revision = props.revision
  if (!props.enabled || !revision || pausedDispatch.value || pending.value || busy.value || ordinaryBusy.value) return
  busy.value = true; error.value = ''
  try {
    const workspace = await sandboxApi.workspace()
    if (!props.enabled || props.revision !== revision) return
    const schemaVersion = workspace.control_schema_version
    const optimizationSchema = schemaVersion === 'sandbox-control-schema/v10' || schemaVersion === 'sandbox-control-schema/v11'
    const globalOptimization = revision.specification.dispatch.strategy === 'GLOBAL_OPTIMIZATION'
    if (globalOptimization && !optimizationSchema) {
      throw new Error('全局多目标优化需要沙箱控制结构 v10 或 v11')
    }
    if (schemaVersion !== 'sandbox-control-schema/v9' && !optimizationSchema) {
      throw new Error('启动需要沙箱控制结构 v9、v10 或 v11')
    }
    // active_execution_id also identifies the LAST terminal execution; it is not a busy flag.
    if (workspace.active_job_id || workspace.workspace_state === 'EXECUTION_RUNNING') throw new Error('沙箱工作库忙；请查看现有任务，不排队')
    confirmedRevision.value = JSON.parse(JSON.stringify(revision)); confirmation.value = true
  } catch (value) { failure(value) } finally { busy.value = false }
}
async function confirmStart() {
  if (!props.enabled || !confirmedRevision.value || pausedDispatch.value || pending.value || busy.value || ordinaryBusy.value
      || isPausedDispatchProfile(confirmedRevision.value.specification.dispatch.algorithmProfileId)) return
  try {
    const request = {clientRequestId: crypto.randomUUID(), runSpecKey: confirmedRevision.value.runSpecKey, revision: confirmedRevision.value.revision}
    // Persist BEFORE the write: reload or response loss must retain the SAME identity.
    retain(request); await submitPending()
  } catch (value) { storageBlocked.value = true; failure(value) }
}
async function resolvePending() {
  if (!pending.value || busy.value) return
  busy.value = true; error.value = ''; confirmedAbsent.value = false
  try {
    const request = pending.value; const receipt = await sandboxApi.startRequest(request.clientRequestId)
    if (receipt.runSpecKey !== request.runSpecKey || receipt.revision !== request.revision) throw new Error('请求绑定不一致，需人工核对')
    localStorage.removeItem(pendingStartKey); pending.value = null
    await router.push(`/sandbox/jobs/${receipt.jobId}`)
  } catch (value) {
    if (value instanceof SandboxApiError && value.code === 'START_REQUEST_NOT_FOUND') {
      confirmedAbsent.value = true; error.value = '当前尚未发现对应任务。这不证明原请求永远不会到达；可显式使用同一请求标识重新提交，不能生成新标识。'
    } else failure(value)
  } finally { busy.value = false }
}
async function retrySameRequest() { if (confirmedAbsent.value && !ordinaryBusy.value) await submitPending() }
onMounted(() => { try { pending.value = parsePendingStart(localStorage.getItem(pendingStartKey)) } catch (value) { storageBlocked.value = true; failure(value) } })
</script>
<style scoped>
.start-panel { padding: 24px; margin-top: 24px; }
.start-heading { display: flex; align-items: flex-start; gap: 12px; margin-bottom: 20px; }
.start-mark { display: flex; align-items: center; justify-content: center; flex-shrink: 0; width: 32px; height: 32px; background: #ecf5ff; color: #337ecc; border-radius: 6px; font-size: 20px; }
h3 { font-size: 17px; font-weight: 600; margin-bottom: 6px; }
p { font-size: 13px; line-height: 1.8; }
.start-actions { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; margin-top: 16px; }
.start-actions .el-button + .el-button { margin-left: 0; }
.start-actions a { font-size: 13px; text-decoration: none; }
.disabled-hint { margin-top: 12px; color: #606266; }
.pending-note { margin-top: 12px; padding: 12px 16px; background: #fdf6ec; border: 1px solid #faecd8; border-radius: 6px; overflow-wrap: anywhere; }
.confirmation-facts { padding: 16px 20px; background: #fafafa; border: 1px solid #ebeef5; border-radius: 6px; }
.confirmation-facts p { color: #303133; overflow-wrap: anywhere; }
.confirmation-facts p + p { margin-top: 10px; }
.confirmation-hint { margin: 16px 0 10px; color: #606266; }
details { padding: 12px 16px; border: 1px solid #ebeef5; border-radius: 6px; background: #fafafa; color: #606266; font-size: 13px; }
summary { cursor: pointer; }
pre { margin-top: 12px; white-space: pre-wrap; overflow-wrap: anywhere; max-height: 240px; overflow: auto; font-size: 12px; line-height: 1.7; }
.confirmation-warning { margin-top: 20px; padding: 14px 16px; color: #92400e; background: #fdf6ec; border: 1px solid #faecd8; border-radius: 6px; }
:global(.sandbox-start-dialog) { color-scheme: light; background: #fff; color: #303133; border-radius: 10px; }
:global(.sandbox-start-dialog .el-dialog__header) { margin-right: 0; padding: 20px 24px; background: #fafafa; border-bottom: 1px solid #ebeef5; border-radius: 10px 10px 0 0; }
:global(.sandbox-start-dialog .el-dialog__body) { padding: 24px; }
:global(.sandbox-start-dialog .el-dialog__footer) { padding: 16px 24px; border-top: 1px solid #ebeef5; }
</style>
