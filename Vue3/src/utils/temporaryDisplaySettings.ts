// 仅供普通仿真的展示层调用。保留实际等待时长和有效的零值。
const hiddenWaitMetrics = new Set(['waitingServiceCompliant', 'cargoOverdueUntransportedTonnes', 'taskOverdueCount']);
export function showOrdinaryMetric(id: string, metric?: { status: string; value: number | null } | null): boolean {
  return !hiddenWaitMetrics.has(id) && metric?.status === 'AVAILABLE' && Number.isFinite(metric.value);
}

/** Temporary presentation switches only. Never use these to gate simulation or API calls. */
export const temporaryDisplaySettings = Object.freeze({
  hideRealtimeEvaluationErrors: true,
});

/** Retain the diagnostic source; only select the cards rendered on screen. */
export function evaluationWarningsForDisplay<T extends { level: 'error' | 'warning' }>(
  warnings: readonly T[],
  hideErrors: boolean = temporaryDisplaySettings.hideRealtimeEvaluationErrors,
): T[] {
  return warnings.filter(warning => !hideErrors || warning.level !== 'error');
}
