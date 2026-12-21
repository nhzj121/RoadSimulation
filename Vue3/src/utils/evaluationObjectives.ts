import type { EvaluationMetricValue } from '../types/evaluation'

export const objectives = [
  { metricId: 'emptyMileageRatio', label: '空载里程率', unit: 'ratio', higher: false, hint: '空载里程占已行驶总里程的比例' },
  { metricId: 'capacityWasteRatio', label: '运力浪费率', unit: 'ratio', higher: false, hint: '有载路段按里程加权的运力浪费率' },
  { metricId: 'unmetDemandRatio', label: '运输需求未达成率', unit: 'ratio', higher: false, hint: '已生成运输需求中尚未交付的吨位占比' },
  { metricId: 'carbonIntensity', label: '碳排放强度', unit: 'kgCO2e/(t·km)', higher: false, hint: '每有效吨公里的碳排放量' },
  { metricId: 'cargoDeliveredTonnes', label: '累计运输吨位', unit: 't', higher: true, hint: '全部已交付运输子项，含中间运输、末端运输和独立运单' },
  { metricId: 'terminalDeliveredTonnes', label: '末端运输吨位', unit: 't', higher: true, hint: '已交付到加工链最终接收节点的吨位，已包含在累计运输吨位中' }
]
export const objectiveIds = objectives.map(o => o.metricId)
export const objective = (id: string) => objectives.find(o => o.metricId === id)
export const objectiveName = (id: string, fallback = id) => objective(id)?.label ?? fallback
export const direction = (id: string) => objective(id)?.higher ? '↑ 越高越优' : '↓ 越低越优'
export const supportedContract = (version?: string) => version === '1.9' || version === '1.10'
export function canCompare(a: string, b: string, id: string) {
  return supportedContract(a) && supportedContract(b) && (a === b || (!!objective(id) && id !== 'terminalDeliveredTonnes'))
}
export function objectiveStatus(m?: EvaluationMetricValue | null) {
  if (!m) return '未记录'
  return ({ AVAILABLE: '可用', NOT_AVAILABLE: '数据不可用', NOT_APPLICABLE: '不适用', NOT_SUPPORTED: '不支持', INVALID: '数据异常' })[m.status] || '数据不可用'
}
// Chart series already express ratios in percentage points.
export function chartNumber(id: string, value: number) {
  return value.toFixed(id === 'carbonIntensity' ? 4 : 2)
}
export function objectiveText(m?: EvaluationMetricValue | null, version?: string) {
  if (!m || m.status !== 'AVAILABLE' || m.value == null || !Number.isFinite(m.value)) return objectiveStatus(m)
  if ((version && !supportedContract(version)) || objective(m.metricId)?.unit !== m.unit) return `${m.value} ${m.unit}`
  if (m.unit === 'ratio') return chartNumber(m.metricId, m.value * 100) + '%'
  return chartNumber(m.metricId, m.value) + (m.unit === 't' ? ' t' : ' kgCO₂e/(t·km)')
}
export function changeLabel(id: string, delta?: number | null) {
  const def = objective(id)
  if (!def || delta == null || !Number.isFinite(delta)) return ''
  if (delta === 0) return '持平'
  return (delta > 0) === def.higher ? '改善' : '恶化'
}
export function signed(value: number, digits: number) {
  const magnitude = Math.abs(value).toFixed(digits)
  if (value && Number(magnitude) === 0) return (value < 0 ? '负，绝对值 < ' : '正，绝对值 < ') + (10 ** -digits).toFixed(digits)
  return (value > 0 ? '+' : value < 0 ? '−' : '') + magnitude
}
export function objectiveDelta(id: string, delta: number | null) {
  if (delta == null || !Number.isFinite(delta)) return '—'
  const unit = objective(id)?.unit
  if (unit === 'ratio') return signed(delta * 100, 2) + ' 个百分点'
  return unit === 't' ? signed(delta, 2) + ' t' : signed(delta, 4) + ' kgCO₂e/(t·km)'
}
