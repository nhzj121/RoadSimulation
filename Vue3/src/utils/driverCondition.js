// 姓名、接单状态和驾驶状态必须来自同一个司机，换人时禁止拼接旧路线数据。
export function currentDriver(task, fallback = {}) {
  const source = task ?? fallback
  return {
    driverId: source.driverId ?? null,
    driverName: source.driverName ?? null,
    driverStatus: source.driverStatus ?? null,
    driverCondition: task?.driverCondition ?? null
  }
}

export function isDriverResting(task) {
  return !task?.previousCondition && task?.driverCondition?.state === 'RESTING'
}

// 回放只接管驾驶档位。实时停车仍由监控快照控制，交接后不能把原司机的档位套给新司机。
export function withPlayedCondition(driver, task, event) {
  if (!event || driver.unassigned || (isDriverResting(driver) && !event.playback)
      || !sameId(event.assignmentId, task.assignmentId) || !sameId(event.vehicleId, task.vehicleId)
      || (driver.driverId != null && !sameId(driver.driverId, event.driverId))) return driver
  return {
    ...driver,
    driverId: event.driverId,
    driverName: driver.driverId == null ? event.driverName : driver.driverName || event.driverName,
    driverStatus: driver.driverId == null ? 'ASSIGNED' : driver.driverStatus || 'ASSIGNED',
    driverCondition: { state: event.currentCondition, remainingSeconds: event.remainingSeconds,
      durationSeconds: event.restDurationSeconds },
    previousCondition: false
  }
}

const sameId = (a, b) => a != null && b != null && String(a) === String(b)
const finished = task => ['COMPLETED', 'CANCELLED', 'FAILED'].includes(task.status)

// 每轮仅保留监控中或仍在播放的任务。历史状态只用于展示，不能写回动画控制数据。
export function driverSnapshots(previous, tasks, playing) {
  const next = new Map()
  for (const task of tasks) {
    if (task.assignmentId == null || task.vehicleId == null) continue
    const key = String(task.assignmentId)
    const old = previous.get(key)
    const prior = sameId(old?.vehicleId, task.vehicleId) ? old : null
    const unassigned = task.driverId === null && !task.driverName
    const id = task.driverId === undefined && !task.driverName ? prior?.driverId : task.driverId
    const same = sameId(prior?.driverId, id) ? prior : null
    const live = !finished(task) && task.driverId != null
    const condition = live && task.driverCondition?.state ? task.driverCondition : null
    next.set(key, {
      vehicleId: task.vehicleId,
      driverId: id ?? null,
      driverName: task.driverName || same?.driverName || null,
      driverStatus: (live && task.driverStatus) || same?.driverStatus || null,
      driverCondition: condition || same?.driverCondition || null,
      previousCondition: !condition && !!same?.driverCondition,
      unassigned
    })
  }
  for (const task of playing) {
    if (!task) continue
    const key = String(task.assignmentId)
    const old = previous.get(key)
    if (!next.has(key) && sameId(old?.vehicleId, task.vehicleId)) {
      next.set(key, { ...old, previousCondition: !!old.driverCondition })
    }
  }
  return next
}

export function displayDriver(snapshots, route) {
  const snapshot = snapshots.get(String(route.assignmentId))
  if (!snapshot) return currentDriver(null, route)
  if (!sameId(snapshot.vehicleId, route.vehicleId)) return currentDriver(null)
  if (snapshot.unassigned) return { ...currentDriver(null), unassigned: true }
  if (snapshot.driverId == null && !snapshot.driverName) return currentDriver(null, route)
  const fallback = sameId(snapshot.driverId, route.driverId) ? route : null
  return {
    ...currentDriver(snapshot),
    driverName: snapshot.driverName || fallback?.driverName || null,
    driverStatus: snapshot.driverStatus || fallback?.driverStatus || null,
    previousCondition: snapshot.previousCondition
  }
}

export function driverLabel(driver, statuses) {
  if (driver.unassigned) return '未分配司机'
  const name = driver.driverName?.trim() || (driver.driverId != null ? String(driver.driverId) : '')
  if (!name) return '司机信息同步中'
  const label = name.startsWith('司机') ? name : '司机 ' + name
  const status = statuses[driver.driverStatus]?.text
  return status ? label + '（' + status + '）' : label
}

export function setRestBadge(icon, resting) {
  const previous = icon.querySelector('[data-driver-rest]')
  if (!resting) {
    previous?.remove()
    return
  }
  if (previous) return
  const badge = document.createElement('span')
  badge.dataset.driverRest = ''
  badge.title = '司机休息中'
  badge.style.cssText = 'position:absolute;left:-12px;top:-14px;display:flex;align-items:flex-end;gap:1px;padding:2px 5px;background:#6138ae;color:white;border:2px solid white;border-radius:12px;box-shadow:0 2px 5px #30205040;pointer-events:none'
  for (const [index, letter] of [...'zzZ'].entries()) {
    const part = document.createElement('span')
    part.textContent = letter
    part.style.font = `800 ${10 + index * 2}px/1 system-ui`
    badge.appendChild(part)
  }
  icon.appendChild(badge)
}
