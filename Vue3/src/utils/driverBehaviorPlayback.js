const drivingStates = new Set(['ENERGETIC', 'NORMAL', 'TIRED', 'EXHAUSTED'])
const epsilon = 1e-8

export function createPlayback(runId, assignmentId) {
  return {
    runId, assignmentId, events: [], receivedSequence: 0, latestSequence: 0,
    playedSequence: 0, backendCompleted: false, current: null,
    legIndex: -1, legProgress: 0, vehicleId: null
  }
}

// 收到的连续前缀才可作下一次请求的游标。缺口之后的记录等待补发。
export function appendHistory(track, row) {
  if (row?.runId !== track.runId || String(row.assignmentId) !== String(track.assignmentId)
      || !Number.isSafeInteger(row.latestSequence) || row.latestSequence < track.latestSequence
      || !Array.isArray(row.events)) return
  track.latestSequence = row.latestSequence
  for (const event of [...row.events].sort((a, b) => a.sequence - b.sequence)) {
    if (event.sequence <= track.receivedSequence) continue
    if (event.sequence !== track.receivedSequence + 1 || event.sequence > track.latestSequence
        || event.runId !== track.runId || String(event.assignmentId) !== String(track.assignmentId)
        || event.vehicleId == null || event.driverId == null
        || !Number.isInteger(event.legIndex) || event.legIndex < 0
        || !Number.isFinite(event.legProgress) || event.legProgress < 0 || event.legProgress > 1) break
    track.events.push(event)
    track.receivedSequence = event.sequence
  }
  track.backendCompleted = row.completed === true && track.receivedSequence === track.latestSequence
}

export function animationLeg(animation) {
  return animation.currentStageIndex ?? (animation.currentStage - 1)
}

// 休息开始后必须让出控制权，同位置的结束事件留到倒计时结束。
export function advancePlayback(track, vehicleId, legIndex, progress, startRest) {
  if (vehicleId == null || !Number.isInteger(legIndex) || legIndex < 0 || !Number.isFinite(progress)) return
  const fraction = Math.min(1, Math.max(0, progress))
  if (track.vehicleId !== vehicleId || legIndex < track.legIndex
      || (legIndex === track.legIndex && fraction + epsilon < track.legProgress)) {
    // 同一任务重新绘制时，从已接收的历史重建当前位置。
    track.playedSequence = 0
    track.current = null
  }
  track.vehicleId = vehicleId
  track.legIndex = legIndex
  track.legProgress = fraction
  while (track.playedSequence < track.receivedSequence) {
    const event = track.events[track.playedSequence]
    if (event.legIndex > legIndex ||
        (event.legIndex === legIndex && event.legProgress > fraction + epsilon)) break
    track.playedSequence++
    if (String(event.vehicleId) !== String(vehicleId)) {
      track.current = null
      continue
    }
    if (event.eventType === 'REST_STARTED') {
      if (startRest?.(event)) break
      continue
    }
    if (event.eventType === 'TASK_ENDED') continue
    if (drivingStates.has(event.currentCondition)) track.current = event
    else if (event.eventType === 'DRIVER_CHANGED') track.current = null
  }
}
