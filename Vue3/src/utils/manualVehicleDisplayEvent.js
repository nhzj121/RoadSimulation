// The same POI may occur more than once, including consecutive LOAD and UNLOAD actions.
export function nextServiceStop(animation) {
  if (!animation || animation.isStopped || animation.isCompleted || animation.servicing) return null
  const assignment = animation.routeData.assignment
  const vrp = Array.isArray(animation.stages)
  const index = vrp ? animation.currentStageIndex : animation.currentStage - 1
  const node = vrp ? animation.stages[index]?.nodeInfo : null
  const action = vrp ? node?.actionType : ['LOAD', 'UNLOAD'][index]
  if (action !== 'LOAD' && action !== 'UNLOAD') return null
  const load = action === 'LOAD'
  return {
    index, action,
    poiId: vrp ? node.poiId : load ? assignment.startPOIId : assignment.endPOIId,
    poiName: (vrp ? node.poiName : load ? assignment.startPOIName : assignment.endPOIName) || '未命名站点',
    label: load ? '装货作业受阻' : '卸货作业受阻'
  }
}

export function matchesServiceStop(animation, target) {
  const stop = nextServiceStop(animation)
  return Boolean(stop && target && stop.index === target.index && stop.action === target.action
    && String(stop.poiId) === String(target.poiId))
}

export function createDisplayEvent({ vehicleId, assignmentId, licensePlate, repair, minutes, serviceStop }) {
  const maxMinutes = repair ? 180 : 240
  if (typeof minutes !== 'number' || !Number.isInteger(minutes) || minutes < 30 || minutes > maxMinutes) {
    throw new Error(`持续时长须为 30–${maxMinutes} 的整数分钟`)
  }
  const durationSeconds = minutes * 60
  const timing = {
    eventId: crypto.randomUUID(), vehicleId, assignmentId, licensePlate, displayOnly: true,
    durationSeconds, elapsedSeconds: 0, remainingSeconds: durationSeconds
  }
  if (serviceStop) {
    return {
      ...timing, serviceStop, status: 'PENDING', speedFactor: 0,
      eventType: serviceStop.action === 'LOAD' ? 'LOADING_DELAY' : 'UNLOADING_DELAY',
      eventTypeText: serviceStop.label
    }
  }
  return {
    ...timing,
    eventType: repair ? 'VEHICLE_BREAKDOWN' : 'TRAFFIC_CONGESTION',
    eventTypeText: repair ? '原地维修' : '拥堵',
    breakdownLevel: repair ? 'MINOR' : null, breakdownPhase: repair ? 'REPAIRING' : null,
    status: 'ACTIVE', speedFactor: repair ? 0 : 0.4
  }
}

// Animation time advances even when this individual vehicle is held at speed zero.
export function advanceDisplayEvent(event, playbackSeconds) {
  if (event.status === 'PENDING') return playbackSeconds
  const affected = Math.min(playbackSeconds, event.durationSeconds - event.elapsedSeconds)
  event.elapsedSeconds += affected
  event.remainingSeconds = Math.ceil(event.durationSeconds - event.elapsedSeconds)
  return playbackSeconds - affected * (1 - event.speedFactor)
}

export function displayEventDuration(seconds) {
  const remaining = Math.max(0, Math.ceil(seconds || 0))
  return `${Math.floor(remaining / 60)} 分 ${remaining % 60} 秒`
}
