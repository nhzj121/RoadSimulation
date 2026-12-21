package org.example.roadsimulation.service;

import org.example.roadsimulation.core.SimulationContext;
import org.example.roadsimulation.dto.DriverBehaviorEvent;
import org.example.roadsimulation.dto.DriverBehaviorEvent.Type;
import org.example.roadsimulation.dto.DriverBehaviorHistoryDTO;
import org.example.roadsimulation.dto.DriverBehaviorHistoryDTO.*;
import org.example.roadsimulation.entity.Assignment.AssignmentStatus;
import org.example.roadsimulation.service.DriverConditionService.Condition;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import static org.example.roadsimulation.dto.DriverBehaviorEvent.Type.*;
import static org.example.roadsimulation.service.DriverConditionService.Condition.*;

/** 保存当前普通仿真批次的任务历史。事务中只捕获值，提交后才发布，查询不驱动状态机。 */
@Service
public class DriverBehaviorHistoryService {
    record Owner(long assignmentId, long vehicleId, long driverId, String name) {}
    record Position(int leg, double meters, double fraction) {}
    private final SimulationContext clock;
    private final Map<Long, Timeline> tasks = new HashMap<>();
    private final Map<Long, LocalDateTime> rests = new HashMap<>();
    private String run;

    public DriverBehaviorHistoryService(SimulationContext clock) {
        this.clock = clock;
    }

    private final class Timeline {
        final List<DriverBehaviorEvent> events = new ArrayList<>();
        Owner owner;
        Position position = new Position(0, 0, 0);
        long seconds;
        long lastLoop = -1;
        Condition state;
        boolean ended;

        void append(Type type, Condition next, LocalDateTime at, Long duration, AssignmentStatus reason) {
            // 同轮内的任务关闭可能仍读到 tickStart，不能早于已经提交的路段事件。
            if (!events.isEmpty()) {
                LocalDateTime last = events.get(events.size() - 1).simulationTime();
                if (at.isBefore(last)) at = last;
            }
            events.add(new DriverBehaviorEvent(run, owner.assignmentId(), owner.vehicleId(), owner.driverId(),
                    owner.name(), events.size() + 1L, type, state, next, position.leg(), position.fraction(),
                    position.meters(), seconds, at, duration, reason));
            state = next;
        }

        void bind(Owner next, Condition initial, LocalDateTime at) {
            if (owner != null && owner.driverId() == next.driverId() && owner.vehicleId() == next.vehicleId()) return;
            rests.remove(next.assignmentId());
            owner = next;
            append(events.isEmpty() ? TASK_STARTED : DRIVER_CHANGED, initial, at, null, null);
        }

        void resumeIfDue(LocalDateTime time) {
            LocalDateTime until = rests.get(owner.assignmentId());
            if (until != null && !time.isBefore(until)) {
                rests.remove(owner.assignmentId());
                append(REST_ENDED, ENERGETIC, until, null, null);
            }
        }
    }

    private boolean current(String id) {
        return id != null && !clock.isDeterministicSandboxRun() && clock.getSimulationRunId().filter(id::equals).isPresent();
    }

    private synchronized void publish(String id, Runnable write) {
        if (!current(id)) return;
        if (!id.equals(run)) {
            clear();
            run = id;
        }
        write.run();
    }

    private void onCommit(String id, Runnable write) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { publish(id, write); }
            });
        } else publish(id, write);
    }

    void bind(String id, Owner owner, Condition state, LocalDateTime at) {
        onCommit(id, () -> {
            Timeline t = tasks.computeIfAbsent(owner.assignmentId(), key -> new Timeline());
            if (!t.ended) t.bind(owner, state, at);
        });
    }

    void progress(String id, Owner owner, Position position, long loop, long seconds, LocalDateTime start,
                  LocalDateTime end, Condition before, Condition decision, Condition after, LocalDateTime until) {
        onCommit(id, () -> {
            Timeline t = tasks.computeIfAbsent(owner.assignmentId(), key -> new Timeline());
            if (t.ended || loop <= t.lastLoop) return;
            t.lastLoop = loop;
            t.bind(owner, before, start);
            t.resumeIfDue(start);
            t.position = position;
            t.seconds += seconds;
            if (decision == RESTING) {
                rests.put(owner.assignmentId(), until);
                t.append(REST_STARTED, decision, end, Duration.between(end, until).getSeconds(), null);
            } else if (decision != before) {
                t.append(CONDITION_CHANGED, decision, end, null, null);
            }
            if (after != decision) t.append(ARRIVAL_RECOVERED, after, end, null, null);
        });
    }

    void end(String id, long taskId, AssignmentStatus reason, LocalDateTime at) {
        onCommit(id, () -> {
            Timeline t = tasks.get(taskId);
            if (t == null || t.ended) return;
            t.resumeIfDue(at);
            rests.remove(taskId);
            t.append(TASK_ENDED, t.state, at, null, reason);
            t.ended = true;
        });
    }

    @EventListener
    public synchronized void onClock(SimulationContext.TimeChanged change) {
        if (change.runId() == null) {
            clear();
        } else if (change.runId().equals(run) && current(run)) {
            for (Long taskId : List.copyOf(rests.keySet())) tasks.get(taskId).resumeIfDue(change.time());
        }
    }

    private void clear() {
        tasks.clear();
        rests.clear();
        run = null;
    }

    public synchronized Batch query(String expectedRun, List<Cursor> cursors) {
        String id = clock.getSimulationRunId().orElse(null);
        if (!current(id) || (expectedRun != null && !expectedRun.equals(id)))
            throw new IllegalStateException("普通仿真批次不存在或已经切换");
        if (cursors == null || cursors.isEmpty()) throw new IllegalArgumentException("请指定运输任务");
        List<DriverBehaviorHistoryDTO> result = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (Cursor cursor : cursors) {
            if (cursor == null || cursor.assignmentId() == null || cursor.assignmentId() <= 0
                    || cursor.afterSequence() < 0 || !seen.add(cursor.assignmentId()))
                throw new IllegalArgumentException("任务编号必须为正且不能重复，事件序号不能为负");
            Timeline t = id.equals(run) ? tasks.get(cursor.assignmentId()) : null;
            int size = t == null ? 0 : t.events.size();
            int from = (int) Math.min(cursor.afterSequence(), size);
            result.add(new DriverBehaviorHistoryDTO(id, cursor.assignmentId(), t != null && t.ended, size,
                    from == size ? List.of() : List.copyOf(t.events.subList(from, size))));
        }
        return new Batch(id, List.copyOf(result));
    }
}
