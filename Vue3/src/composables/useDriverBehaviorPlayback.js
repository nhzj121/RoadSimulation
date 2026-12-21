import { shallowReactive } from 'vue'
import { queryDriverBehaviors } from '../api/driverBehavior.js'
import { animationLeg, appendHistory, createPlayback } from '../utils/driverBehaviorPlayback.js'
import { cancelRest, clearRestRun, forgetRest, interruptedByHandoff, restoreRest, stepRestFrame } from '../utils/driverRestPlayback.js'
import { handoffOrigin } from '../utils/driverPlaybackProgress.js'
import { displayedCondition } from '../utils/driverConditionDisplay.js'

const terminal = new Set(['COMPLETED', 'CANCELLED', 'FAILED'])

export function useDriverBehaviorPlayback({ http, enabled, paused, excluded }) {
  const tracks = new Map()
  // 逐帧进度、历史队列无需响应式，只有实际切换的事件触发展示刷新。
  const displayed = shallowReactive(new Map())
  let runId = null
  let pending = null

  function clear(keep = false) {
    pending?.abort()
    if (!keep) clearRestRun(runId)
    pending = null
    runId = null
    tracks.clear()
    displayed.clear()
  }

  function remove(id) {
    const track = tracks.get(String(id))
    if (track && !track.rest) forgetRest(track)
    tracks.delete(String(id))
    displayed.delete(String(id))
  }

  function ensure(id) {
    const key = String(id)
    if (!tracks.has(key)) {
      const track = createPlayback(runId, id)
      restoreRest(track)
      tracks.set(key, track)
    }
    return tracks.get(key)
  }

  function publish(track, event = track.current) {
    if (track.published === event) return
    track.published = event
    const key = String(track.assignmentId)
    if (event) displayed.set(key, { ...event, playback: true })
    else displayed.delete(key)
  }

  function frame({ assignmentId, vehicleId, leg, local, rate, seconds, realSeconds, recovery, origin }) {
    if (!runId || !enabled() || paused() || (!recovery && excluded(String(assignmentId)))) return null
    const track = ensure(assignmentId)
    const start = recovery ? handoffOrigin(track, vehicleId, leg, origin) : 0
    if (start == null || track.cancelled || (track.liveActive && track.liveVehicle === vehicleId)) return null
    track.recovery = recovery
    const position = stepRestFrame(track, vehicleId, leg, local, rate, seconds, start)
    publish(track, displayedCondition(track, realSeconds, start))
    return track.current ? { position, resting: Boolean(track.rest) } : null
  }

  function useLive(animation, condition) {
    const track = tracks.get(String(animation.assignmentId))
    if (!track || !enabled() || excluded(String(animation.assignmentId))) return true
    if (animation.replacementRecoveryMode && handoffOrigin(track, animation.vehicleId, animationLeg(animation)) == null) return true
    // 已按实时快照停车时，等同一休息解除再切换，避免历史到达导致提前开车。
    if (track.liveActive) {
      track.liveActive = condition?.restUntil === track.liveUntil && track.liveVehicle === animation.vehicleId
      if (track.liveActive || !condition) return true
    }
    if (track.receivedSequence) return false
    if (condition?.restUntil && track.checked) {
      track.liveVehicle = animation.vehicleId
      track.liveUntil = condition.restUntil
      track.liveActive = true
    }
    return track.checked === true
  }

  function update(animation) {
    if (!runId || paused() || animation.replacementDisplayFrozen
        || animation.isPaused || animation.isStopped || animation.isCompleted) return
    frame({ assignmentId: animation.assignmentId, vehicleId: animation.vehicleId,
      leg: animationLeg(animation), local: animation.currentProgress, rate: 0, seconds: 0,
      recovery: animation.replacementRecoveryMode, origin: animation.recoveryOrigin })
  }

  async function sync(id, assignments, playing) {
    if (!enabled()) return clear()
    if (!id) return
    if (id !== runId) {
      clear()
      runId = id
    }
    const wanted = new Set()
    const include = task => {
      if (task?.assignmentId == null) return
      const key = String(task.assignmentId)
      if (excluded(key) && !task.handedOff) return
      wanted.add(key)
      ensure(task.assignmentId)
    }
    for (const task of assignments) {
      if (!terminal.has(task.status)) include(task)
      if (['FAILED', 'CANCELLED'].includes(task.status)) {
        const track = tracks.get(String(task.assignmentId))
        if (track) {
          track.cancelled = true
          cancelRest(track)
          publish(track)
        }
      }
    }
    for (const task of playing) include(task)
    for (const key of tracks.keys()) if (!wanted.has(key)) remove(key)
    if (pending || paused()) return

    const requested = new Map()
    const cursors = []
    for (const [key, track] of tracks) {
      if (track.backendCompleted) continue
      requested.set(key, track)
      cursors.push({ assignmentId: track.assignmentId, afterSequence: track.receivedSequence })
    }
    if (!cursors.length) return
    const request = new AbortController()
    pending = request
    try {
      const batch = await queryDriverBehaviors(http, id, cursors, request.signal)
      if (pending !== request || !enabled() || batch?.runId !== runId || !Array.isArray(batch.assignments)) return
      for (const row of batch.assignments) {
        const key = String(row?.assignmentId)
        const track = requested.get(key)
        if (!track || track !== tracks.get(key)) continue
        appendHistory(track, row)
        const last = track.events.at(-1)
        if (['FAILED','CANCELLED'].includes(last?.endReason)) {
          track.cancelled = true
          cancelRest(track)
          publish(track)
        }
        if (track.rest && interruptedByHandoff(track, track.rest.event)) {
          cancelRest(track)
          publish(track)
        }
        if (!paused() && track.vehicleId != null && !track.rest && !track.recovery && !track.cancelled) {
          frame({ assignmentId: track.assignmentId, vehicleId: track.vehicleId, leg: track.legIndex,
            local: track.legProgress, rate: 0, seconds: 0 })
        }
      }
    } catch (error) {
      if (!request.signal.aborted) console.warn('[司机行为] 历史同步失败，将在下一轮重试', error.message)
    } finally {
      for (const track of requested.values()) track.checked = true
      if (pending === request) pending = null
    }
  }

  function current(task) {
    const key = String(task.assignmentId)
    if (!enabled() || (excluded(key) && !task.handedOff)) return null
    return displayed.get(key)
  }

  return { sync, update, frame, useLive, current, remove, clear }
}
