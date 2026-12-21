package org.example.roadsimulation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.roadsimulation.core.SimulationContext;
import org.example.roadsimulation.core.SimulationTick;
import org.example.roadsimulation.entity.Assignment;
import org.example.roadsimulation.entity.AssignmentLeg;
import org.example.roadsimulation.entity.AssignmentNode;
import org.example.roadsimulation.entity.Driver;
import org.example.roadsimulation.entity.Vehicle;
import org.springframework.beans.factory.annotation.Autowired;
import org.example.roadsimulation.sandbox.random.SandboxRandomDomain;
import org.example.roadsimulation.sandbox.random.SandboxRandomProtocol;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** 普通仿真的司机精力，随司机跨任务保留，与派单占用状态相互独立。 */
@Service
public class DriverConditionService {
    private static final int INTERVAL_SECONDS = 1800;
    private static final int REST_MINUTES = 30;
    private static final int STAY_DECREMENT = 8;

    public enum Condition {
        // 基础恶化概率、基础休息概率、每次保持后分给休息的百分点。其余增量分给恶化。
        ENERGETIC(30, 0, 0), NORMAL(20, 5, 2), TIRED(25, 25, 2),
        EXHAUSTED(0, 70, STAY_DECREMENT), RESTING(0, 0, 0);

        private final int worsenPercent;
        private final int restPercent;
        private final int restIncrement;
        private final int maxAdjustments;

        Condition(int worsenPercent, int restPercent, int restIncrement) {
            this.worsenPercent = worsenPercent;
            this.restPercent = restPercent;
            this.restIncrement = restIncrement;
            // 只扣完整的 8 个百分点，至少留下 1 个百分点。四档实际下限为 6、3、2、6。
            int stayPercent = 100 - worsenPercent - restPercent;
            this.maxAdjustments = (stayPercent - 1) / STAY_DECREMENT;
        }

        Condition decide(double draw, long unchangedDecisions) {
            if (this == RESTING) throw new IllegalStateException("Rest is timed");
            int steps = (int) Math.min(unchangedDecisions, maxAdjustments);
            int rest = restPercent + steps * restIncrement;
            int worsen = worsenPercent + steps * (STAY_DECREMENT - restIncrement);
            if (draw < rest / 100.0) return RESTING;
            if (draw < (rest + worsen) / 100.0) return values()[ordinal() + 1];
            return this;
        }

        Condition recoverOne() {
            return values()[Math.max(0, ordinal() - 1)];
        }
    }

    public record Snapshot(Condition state, LocalDateTime restUntil) {}

    private record State(Condition state, long remainder, long decisions, long unchangedDecisions,
                         LocalDateTime restUntil) {
        static final State INITIAL = new State(Condition.ENERGETIC, 0, 0, 0, null);

        State at(LocalDateTime time) {
            return restUntil != null && !time.isBefore(restUntil)
                    ? new State(Condition.ENERGETIC, remainder, decisions, 0, null) : this;
        }
    }

    private final SimulationContext clock;
    private final String seed;
    private final boolean enabled;
    private final SandboxRandomProtocol random;
    private final Map<Long, State> drivers = new HashMap<>();
    private String runId;
    @Autowired private DriverBehaviorHistoryService history;

    private DriverBehaviorHistoryService.Owner owner(Assignment task, Vehicle vehicle, Driver driver) {
        if (task.getId() == null || vehicle == null || vehicle.getId() == null || driver == null || driver.getId() == null)
            return null;
        return new DriverBehaviorHistoryService.Owner(task.getId(), vehicle.getId(), driver.getId(), driver.getDriverName());
    }

    public void recordOwner(Assignment task, Vehicle vehicle, Driver driver) {
        recordOwner(task, vehicle, driver, clock.getCurrentSimTime());
    }

    public void recordOwner(Assignment task, Vehicle vehicle, Driver driver, LocalDateTime at) {
        String run = currentRun();
        if (run == null || history == null || task == null) return;
        var owner = owner(task, vehicle, driver);
        if (owner == null) return;
        var time = at == null ? clock.getCurrentSimTime() : at;
        history.bind(run, owner, read(run, owner.driverId(), time).state(), time);
    }

    public void recordEnd(Assignment task) {
        String run = currentRun();
        if (run != null && history != null && task.getId() != null)
            history.end(run, task.getId(), task.getStatus(), clock.getCurrentSimTime());
    }

    public DriverConditionService(SimulationContext clock, ObjectMapper mapper,
            @Value("${app.simulation.driver-behavior.root-seed:0}") String seed,
            @Value("${app.simulation.driver-condition.enabled:true}") boolean enabled) {
        this.clock = clock;
        this.seed = seed;
        this.enabled = enabled;
        this.random = new SandboxRandomProtocol(mapper);
    }

    private String currentRun() {
        return enabled && !clock.isDeterministicSandboxRun() ? clock.getSimulationRunId().orElse(null) : null;
    }

    private synchronized State read(String run, Long driverId, LocalDateTime time) {
        if (!run.equals(runId)) return State.INITIAL;
        return drivers.getOrDefault(driverId, State.INITIAL).at(time);
    }

    // 已结束任务仍保留 assignedDriver，不能借历史关联读到司机新任务的休息状态。
    private Long activeDriverId(Assignment assignment) {
        if (assignment == null || assignment.getAssignedDriver() == null
                || assignment.isCompleted() || assignment.isCancelled()
                || assignment.getStatus() == Assignment.AssignmentStatus.FAILED) return null;
        return assignment.getAssignedDriver().getId();
    }

    public Snapshot snapshot(Assignment assignment) {
        String run = currentRun();
        Long id = run == null ? null : activeDriverId(assignment);
        if (id == null) return null;
        State value = read(run, id, clock.getCurrentSimTime());
        return new Snapshot(value.state(), value.restUntil());
    }

    public boolean resting(Assignment assignment, LocalDateTime at) {
        String run = currentRun();
        Long id = run == null ? null : activeDriverId(assignment);
        return id != null && read(run, id, at).state() == Condition.RESTING;
    }

    double draw(long driverId, long decision) {
        return random.random(seed, SandboxRandomDomain.DRIVER_BEHAVIOR_TRANSITION,
                Map.of("policy", "driving-condition-v1", "driverId", driverId, "decision", decision)).nextDouble();
    }

    /** 调用方已按任务、轮次去重。只计实际行驶秒数，只有产生位移的到站才恢复。 */
    public void onProgress(Assignment task, AssignmentLeg leg, SimulationTick tick, long drivingSeconds,
                           boolean completed) {
        String run = currentRun();
        Long id = run == null ? null : activeDriverId(task);
        if (id == null || (drivingSeconds == 0 && !completed)) return;
        State before = read(run, id, tick.tickStart());
        if (before.state() == Condition.RESTING) return;
        if (leg.getPlannedDistanceMeters() <= 0) {
            // 零距离完成也要定位到正确的路段，但不累计驾驶时间、不恢复精力。
            if (completed) trackProgress(run, task, leg, tick, 0, before.state(), before.state(), before);
            return;
        }
        boolean arrival = completed && (leg.getToNode() == null
                || leg.getToNode().getActionType() != AssignmentNode.NodeActionType.PASS_BY);
        long seconds = before.remainder() + drivingSeconds;
        long decisions = before.decisions();
        long unchangedDecisions = before.unchangedDecisions();
        Condition condition = before.state();
        // 普通仿真每轮最多驾驶 1800 秒。恰好到站时优先处理到站恢复，不追加路边停车。
        if (seconds >= INTERVAL_SECONDS) {
            seconds -= INTERVAL_SECONDS;
            Condition choice = condition.decide(draw(id, decisions++), unchangedDecisions);
            if (!arrival || choice != Condition.RESTING) condition = choice;
            unchangedDecisions = condition == before.state() ? unchangedDecisions + 1 : 0;
        }
        Condition decision = condition;
        if (arrival) condition = condition.recoverOne();
        // 恶化后同轮到站恢复也算发生过变化。已经充沛且未变档的到站保留计数。
        if (condition != decision) unchangedDecisions = 0;
        State after = new State(condition, seconds, decisions, unchangedDecisions,
                condition == Condition.RESTING ? tick.tickEnd().plusMinutes(REST_MINUTES) : null);
        trackProgress(run, task, leg, tick, drivingSeconds, before.state(), decision, after);
        // 每个任务独立提交，失败回滚时不得消耗判定次数或提前改变司机状态。
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { publish(run, id, after); }
            });
        } else {
            publish(run, id, after);
        }
    }

    private void trackProgress(String run, Assignment task, AssignmentLeg leg, SimulationTick tick,
                               long drivingSeconds, Condition before, Condition decision, State after) {
        if (history == null || leg.getSequenceIndex() == null) return;
        var owner = owner(task, task.getAssignedVehicle(), task.getAssignedDriver());
        if (owner == null) return;
        double meters = leg.getExecutedDistanceMeters();
        double planned = leg.getPlannedDistanceMeters();
        var position = new DriverBehaviorHistoryService.Position(leg.getSequenceIndex(), meters,
                planned == 0 ? 1.0 : Math.min(1.0, meters / planned));
        history.progress(run, owner, position, tick.loopIndex(), drivingSeconds, tick.tickStart(),
                tick.tickEnd(), before, decision, after.state(), after.restUntil());
    }

    private synchronized void publish(String run, Long driverId, State state) {
        if (!Objects.equals(run, currentRun())) return;
        if (!run.equals(runId)) {
            drivers.clear();
            runId = run;
        }
        drivers.put(driverId, state);
    }
}
