import { advancePlayback } from './driverBehaviorPlayback.js'
import { originalProgress, remainingProgress } from './driverPlaybackProgress.js'

const prefix = 'driver-rest:v1:'
const key = track => prefix + track.runId + ':' + track.assignmentId

export function restoreRest(track) {
  try {
    const saved = JSON.parse(sessionStorage.getItem(key(track)))
    if (saved && Number.isSafeInteger(saved.sequence) && Number.isFinite(saved.remaining)
        && saved.remaining >= 0) track.checkpoint = saved
  } catch { /* 无会话存储时使用内存 */ }
}

export function forgetRest(track) {
  try { sessionStorage.removeItem(key(track)) } catch { /* 无会话存储 */ }
}

export function clearRestRun(runId) {
  if (!runId) return
  try {
    for (let i = sessionStorage.length - 1; i >= 0; i--) {
      const name = sessionStorage.key(i)
      if (name?.startsWith(prefix + runId + ':')) sessionStorage.removeItem(name)
    }
  } catch { /* 浏览器禁用存储时仅释放内存 */ }
}

function checkpoint(track, event, remaining) {
  const saved = track.checkpoint
  if (saved?.sequence === event.sequence && Math.ceil(saved.remaining) === Math.ceil(remaining)) return
  track.checkpoint = { sequence: event.sequence, driverId: event.driverId, vehicleId: event.vehicleId,
    legIndex: event.legIndex, progress: track.legProgress, remaining }
  try { sessionStorage.setItem(key(track), JSON.stringify(track.checkpoint)) } catch { /* 无会话存储 */ }
}

// 交接可中断休息，后端此时不再为原司机生成 REST_ENDED。
// 已经完整结束的休息仍需回放，即使同一批数据还包含之后的交接。
export function interruptedByHandoff(track, event) {
  for (let i = event.sequence; i < track.events.length; i++) {
    const next = track.events[i]
    if (next.eventType === 'REST_ENDED') return false
    if (next.eventType === 'DRIVER_CHANGED') return true
  }
  return false
}

function beginRest(track, event, leg, from) {
  const duration = event.restDurationSeconds
  if (!(Number.isFinite(duration) && duration > 0) || event.legIndex !== leg) return false
  const saved = track.checkpoint
  if (track.liveUntil && String(track.liveVehicle) === String(event.vehicleId)
      && Date.parse(event.simulationTime) + duration * 1000 === Date.parse(track.liveUntil)) {
    checkpoint(track, event, 0)
    track.current = { ...event, currentCondition: 'ENERGETIC' }
    return false
  }
  if (saved?.sequence > event.sequence) return false
  const resume = saved?.sequence === event.sequence && saved.driverId === event.driverId
    && saved.vehicleId === event.vehicleId && saved.legIndex === leg
  if (resume && !(saved.remaining > 0)) {
    track.current = { ...event, currentCondition: 'ENERGETIC' }
    return false
  }
  // 同一段晚到的事件就地补休。跨段、换人、已终止的任务不回跳。
  if (from >= 1 && event.legProgress < from && !resume) return false
  if (interruptedByHandoff(track, event)) return false
  track.rest = { event, remaining: resume ? Math.min(duration, saved.remaining) : duration }
  return true
}

export function cancelRest(track) {
  if (!track.rest) return
  checkpoint(track, track.rest.event, 0)
  track.rest = null
  track.current = null
}

// speed 为每播放秒走过的局部路段比例。仅行驶受天气、拥堵、维修影响。
export function stepRestFrame(track, vehicleId, leg, local, speed, seconds, origin = 0) {
  let position = originalProgress(origin, local)
  const rate = speed * (1 - origin)
  if (track.rest && (track.rest.event.legIndex !== leg || String(track.rest.event.vehicleId) !== String(vehicleId))) {
    cancelRest(track)
  }
  while (true) {
    if (track.rest) {
      const { event, remaining } = track.rest
      const used = Math.min(seconds, remaining)
      seconds -= used
      track.rest.remaining -= used
      checkpoint(track, event, track.rest.remaining)
      if (track.rest.remaining > 0) {
        const left = Math.ceil(track.rest.remaining)
        if (track.current?.remainingSeconds !== left || track.current.sequence !== event.sequence)
          track.current = { ...event, remainingSeconds: left }
        break
      }
      track.rest = null
      // 结束记录可能尚未同步。倒计时独立完成，迟到的 REST_ENDED 只确认恢复。
      track.current = { ...event, currentCondition: 'ENERGETIC' }
    }
    const target = Math.min(1, position + rate * seconds)
    advancePlayback(track, vehicleId, leg, target, event => beginRest(track, event, leg, position))
    if (!track.rest) {
      position = target
      break
    }
    const stop = Math.min(target, Math.max(position, track.rest.event.legProgress))
    if (rate > 0) seconds = Math.max(0, seconds - (stop - position) / rate)
    track.legProgress = position = stop
  }
  return remainingProgress(origin, position)
}
