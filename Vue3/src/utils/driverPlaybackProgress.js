export function originalProgress(start, local) {
  return start + (1 - start) * local
}

export function remainingProgress(start, original) {
  return start >= 1 ? 1 : Math.max(0, Math.min(1, (original - start) / (1 - start)))
}

// 接替司机以实际交接事件为界，后续路段恢复完整的 [0,1] 区间。
export function handoffOrigin(track, vehicleId, leg, fallback) {
  const change = track.events.findLast(event => event.eventType === 'DRIVER_CHANGED'
    && String(event.vehicleId) === String(vehicleId))
  if (!change || change.legIndex > leg) return null
  if (change.legIndex < leg) return 0
  return Number.isFinite(fallback) && fallback >= change.legProgress && fallback <= 1
    ? fallback : change.legProgress
}
