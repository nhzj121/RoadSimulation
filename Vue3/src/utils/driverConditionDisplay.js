// 仅调整普通驾驶标签。最短时长按前端实际播放秒数计算，不受全局时间压缩影响。
const DISPLAY_SPEED = 1.5
const MIN_VISIBLE_SECONDS = 1.5

// 首批历史到达时车辆可能已经越过多个档位，只补播当前路段、当前司机的连续变化。
function firstCondition(track) {
  let event = track.current
  while (event.eventType === 'CONDITION_CHANGED' && event.legIndex === track.legIndex) {
    const prior = track.events[event.sequence - 2]
    if (!prior || prior.driverId !== event.driverId || prior.vehicleId !== event.vehicleId
        || prior.eventType === 'REST_STARTED') break
    event = prior
  }
  return event
}

// 独立于车辆和停车事件的播放游标，只预读同一路段、同一司机的连续驾驶档位。
export function displayedCondition(track, realSeconds, origin) {
  const { current, events, legIndex, legProgress } = track
  let label = track.label
  if (track.rest || track.cancelled) {
    track.label = null
    return current
  }

  // 监控补发可以更新已有标签，但不能启动计时或累计可见时长。
  if (!label && realSeconds == null) return current
  if (!current) {
    track.label = { leg: legIndex, position: legProgress }
    return null
  }
  if (!label?.event || label.leg !== legIndex || label.event.driverId !== current.driverId
      || label.event.vehicleId !== current.vehicleId || legProgress + 1e-8 < label.position) {
    const event = !track.published ? firstCondition(track) : current
    label = track.label = { leg: legIndex, event, elapsed: 0 }
  }
  label.position = legProgress
  label.elapsed += realSeconds ?? 0

  // 实际到站、换人、休息结束优先。即使同一帧跨过多个事件，也不能继续显示旧档位。
  for (let i = label.event.sequence; i < current.sequence; i++) {
    if (events[i].eventType !== 'CONDITION_CHANGED') {
      label.event = current
      label.elapsed = 0
      break
    }
  }
  const anchor = label.event
  if (anchor.eventType !== 'CONDITION_CHANGED') {
    label.start = anchor.legIndex === legIndex ? Math.max(origin, anchor.legProgress) : origin
  }
  const start = label.start ?? origin
  const limit = start + (legProgress - start) * DISPLAY_SPEED
  for (let i = label.event.sequence; i < track.receivedSequence; i++) {
    const next = events[i]
    if (next.eventType !== 'CONDITION_CHANGED' || next.legIndex !== legIndex
        || next.vehicleId !== current.vehicleId || next.driverId !== current.driverId
        || next.legProgress > limit + 1e-8) break
    if (next.currentCondition !== label.event.currentCondition) {
      if (label.elapsed + 1e-8 < MIN_VISIBLE_SECONDS) break
      label.elapsed = 0
    }
    label.event = next
  }
  return label.event
}
