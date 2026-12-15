package org.example.roadsimulation.service;

import org.example.roadsimulation.core.SimulationTick;
import org.example.roadsimulation.entity.Assignment;
import org.example.roadsimulation.entity.AssignmentLeg;
import org.example.roadsimulation.entity.Vehicle;
import org.example.roadsimulation.evaluation.EnvironmentScenarioSnapshot;
import org.example.roadsimulation.evaluation.ReproducibleEnvironmentScenarioService;
import org.example.roadsimulation.evaluation.VehicleEnergyEmissionModel;
import org.example.roadsimulation.repository.AssignmentLegRepository;
import org.example.roadsimulation.repository.AssignmentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Phase 7D：支持可复现环境影响的后端权威运输路段进度服务。
 *
 * <p>本服务计算“走到哪里”并在同一事务累计 Phase 8 能耗事实；路段新完成时把唯一事件交给
 * {@link TransportLifecycleService}。货物、任务和车辆动作仍由生命周期服务执行，
 * 避免进度服务演变为新的巨型业务类。</p>
 */
@Service
public class TransportProgressService {

    private static final Logger log = LoggerFactory.getLogger(TransportProgressService.class);
    // Phase 4：COMPLETED 是严格终态；Phase 3 为对比而保留的追赶语义在切权后删除。
    private static final List<Assignment.AssignmentStatus> PROGRESS_ELIGIBLE_STATUSES = List.of(
            Assignment.AssignmentStatus.IN_PROGRESS
    );

    private final AssignmentRepository assignmentRepository;
    private final AssignmentLegRepository assignmentLegRepository;
    // Phase 4：路段完成后只通知生命周期服务，不在本类散写车辆/货物状态。
    private final TransportLifecycleService transportLifecycleService;
    private final TransactionTemplate assignmentProgressTransaction;
    // Phase 7D：生产推进必须读取与评价侧同源的确定性环境快照，不读取前端或路线动画状态。
    private final ReproducibleEnvironmentScenarioService environmentScenarioService;
    private WeatherEnvironmentService weatherEnvironmentService;
    private org.example.roadsimulation.repository.TransportRandomEventRepository transportRandomEventRepository;
    private DriverResourceService driverResources;
    @Autowired private DriverConditionService driverConditions;
    private org.example.roadsimulation.repository.TransportExecutionSegmentRepository executionSegments;

    @Autowired
    public void setExecutionResources(DriverResourceService resources,
            org.example.roadsimulation.repository.TransportExecutionSegmentRepository segments) {
        driverResources=Objects.requireNonNull(resources);executionSegments=Objects.requireNonNull(segments);
    }

    @Autowired
    public void setTransportRandomEventRepository(org.example.roadsimulation.repository.TransportRandomEventRepository repository){
        this.transportRandomEventRepository=Objects.requireNonNull(repository);
    }

    @Autowired
    public void setWeatherEnvironmentService(WeatherEnvironmentService weatherEnvironmentService) {
        this.weatherEnvironmentService = Objects.requireNonNull(weatherEnvironmentService);
    }
    // Phase 8：只消费本服务已经确定的距离增量，不参与路线、状态机或任务分配决策。
    private final VehicleEnergyEmissionModel energyEmissionModel;

    public TransportProgressService(
            AssignmentRepository assignmentRepository,
            AssignmentLegRepository assignmentLegRepository,
            TransportLifecycleService transportLifecycleService,
            PlatformTransactionManager transactionManager
    ) {
        // Phase 7D：四参数构造器只保留旧单元测试的无环境基线口径；生产 Spring 使用五参数构造器。
        this(
                assignmentRepository,
                assignmentLegRepository,
                transportLifecycleService,
                transactionManager,
                null,
                VehicleEnergyEmissionModel.defaultModel()
        );
    }

    public TransportProgressService(
            AssignmentRepository assignmentRepository,
            AssignmentLegRepository assignmentLegRepository,
            TransportLifecycleService transportLifecycleService,
            PlatformTransactionManager transactionManager,
            ReproducibleEnvironmentScenarioService environmentScenarioService
    ) {
        this.assignmentRepository = assignmentRepository;
        this.assignmentLegRepository = assignmentLegRepository;
        this.transportLifecycleService = Objects.requireNonNull(
                transportLifecycleService,
                "transportLifecycleService must not be null"
        );
        // Phase 4：每个任务使用独立事务；路段完成和对应车辆动作在同一事务中提交。
        this.assignmentProgressTransaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null")
        );
        this.assignmentProgressTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.environmentScenarioService = environmentScenarioService;
        // Phase 8：五参数构造器保留旧测试兼容，并使用与生产默认配置一致的代理模型。
        this.energyEmissionModel = VehicleEnergyEmissionModel.defaultModel();
    }

    @Autowired
    public TransportProgressService(
            AssignmentRepository assignmentRepository,
            AssignmentLegRepository assignmentLegRepository,
            TransportLifecycleService transportLifecycleService,
            PlatformTransactionManager transactionManager,
            ReproducibleEnvironmentScenarioService environmentScenarioService,
            VehicleEnergyEmissionModel energyEmissionModel
    ) {
        this.assignmentRepository = assignmentRepository;
        this.assignmentLegRepository = assignmentLegRepository;
        this.transportLifecycleService = Objects.requireNonNull(
                transportLifecycleService,
                "transportLifecycleService must not be null"
        );
        // Phase 8：继续沿用每任务独立事务，距离、能耗、排放和路段完成事件原子提交。
        this.assignmentProgressTransaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null")
        );
        this.assignmentProgressTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.environmentScenarioService = environmentScenarioService;
        this.energyEmissionModel = Objects.requireNonNull(
                energyEmissionModel,
                "energyEmissionModel must not be null"
        );
    }

    /**
     * Phase 7D：推进当前数据库中所有 IN_PROGRESS 且仍有未完成路段的任务。
     * 同一个 tick 只解析一次确定性环境快照，所有候选任务共享完全相同的旅行时间因子。
     */
    public List<TransportProgressResult> advanceAllActiveAssignments(SimulationTick tick) {
        requireTick(tick);
        List<Long> assignmentIds = assignmentLegRepository.findProgressCandidateAssignmentIds(
                AssignmentLeg.ProgressStatus.COMPLETED,
                PROGRESS_ELIGIBLE_STATUSES
        );
        if (assignmentIds == null || assignmentIds.isEmpty()) {
            return List.of();
        }

        // Phase 7D：先固定本轮因子再逐任务开事务，禁止某个任务因调用顺序获得不同环境。
        double travelTimeFactor = resolveTravelTimeFactor(tick);

        List<TransportProgressResult> results = new ArrayList<>();
        for (Long assignmentId : assignmentIds) {
            if (assignmentId != null) {
                try {
                    // Phase 4：TransactionTemplate 保证每个 Assignment 的路段+动作事件独立提交或回滚。
                    TransportProgressResult result = assignmentProgressTransaction.execute(
                            status -> advanceAssignmentWithFactor(assignmentId, tick, travelTimeFactor)
                    );
                    if (result == null) {
                        throw new IllegalStateException("Authoritative progress transaction returned no result");
                    }
                    results.add(result);
                } catch (RuntimeException ex) {
                    // Phase 7D：单任务失败仍作为数据返回；环境接入不能破坏原有的逐任务故障隔离。
                    log.error(
                            "[Phase7D Progress] assignment failed but remaining assignments continue. assignmentId={}, loop={}, reason={}",
                            assignmentId,
                            tick.loopIndex(),
                            ex.getMessage(),
                            ex
                    );
                    results.add(new TransportProgressResult(
                            assignmentId,
                            null,
                            null,
                            tick.loopIndex(),
                            TransportProgressResult.Outcome.FAILED,
                            0L,
                            tick.availableSeconds(),
                            false,
                            false,
                            ex.getMessage()
                    ));
                }
            }
        }
        return List.copyOf(results);
    }

    /**
     * Phase 4：以方案 A 推进一个任务——本轮最多完成当前一个路段，剩余时间不传给下一状态。
     * 该公开入口也用于确定性数学测试和以后按任务重放诊断。
     */
    @Transactional
    public TransportProgressResult advanceAssignment(Long assignmentId, SimulationTick tick) {
        if (assignmentId == null) {
            throw new IllegalArgumentException("assignmentId must not be null");
        }
        requireTick(tick);
        // Phase 7D：诊断/单任务公开入口同样按当前 tick 解析因子，不能绕过环境影响。
        return advanceAssignmentWithFactor(assignmentId, tick, resolveTravelTimeFactor(tick));
    }

    private TransportProgressResult advanceAssignmentWithFactor(
            Long assignmentId,
            SimulationTick tick,
            double travelTimeFactor
    ) {
        if (assignmentId == null) {
            throw new IllegalArgumentException("assignmentId must not be null");
        }
        requireTick(tick);
        requireTravelTimeFactor(travelTimeFactor);

        Assignment assignment = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Assignment not found: " + assignmentId));
        // Phase 4：只有 IN_PROGRESS 任务能消费路段时间；任何终态都不得追赶进度。
        if (!PROGRESS_ELIGIBLE_STATUSES.contains(assignment.getStatus())) {
            return result(
                    assignment,
                    null,
                    tick,
                    TransportProgressResult.Outcome.ASSIGNMENT_NOT_ELIGIBLE,
                    0L,
                    tick.availableSeconds(),
                    false,
                    false
            );
        }

        // Phase 3 二次修复：只有具备推进资格的任务才要求存在规划路段；取消/失败/未开始任务应直接返回不推进结果。
        List<AssignmentLeg> legs = orderedAndValidatedLegs(assignmentId);
        int currentLegIndex = assignment.getCurrentLegIndex();
        // Phase 3 修复：先校验游标与整条路段状态链，再做重复 tick 判断；否则脏游标可能借由幂等分支被静默掩盖。
        validateLegCursorState(assignmentId, legs, currentLegIndex);

        Optional<AssignmentLeg> alreadyProcessed = legs.stream()
                .filter(leg -> Objects.equals(leg.getLastProcessedLoopIndex(), tick.loopIndex()))
                .findFirst();
        if (alreadyProcessed.isPresent()) {
            AssignmentLeg duplicateLeg = alreadyProcessed.get();
            // Phase 3：扫描整项任务而非只看 currentLegIndex，防止完成路段后重复 tick 错推下一路段。
            return result(
                    assignment,
                    duplicateLeg,
                    tick,
                    TransportProgressResult.Outcome.DUPLICATE_TICK_SKIPPED,
                    0L,
                    tick.availableSeconds(),
                    // Phase 4：重复 tick 不能重放历史路段完成和生命周期事件。
                    false,
                    false
            );
        }

        int latestProcessedLoop = legs.stream()
                .map(AssignmentLeg::getLastProcessedLoopIndex)
                .filter(Objects::nonNull)
                .max(Integer::compareTo)
                .orElse(-1);
        // Phase 3：相同 tick 是幂等跳过；更早的 tick 表示调用顺序错误，不能倒退覆盖新进度。
        if (tick.loopIndex() < latestProcessedLoop) {
            throw new IllegalStateException(
                    "Out-of-order simulation tick for assignment " + assignmentId
                            + ": latest=" + latestProcessedLoop + ", incoming=" + tick.loopIndex()
            );
        }

        if (currentLegIndex == legs.size()) {
            return result(
                    assignment,
                    null,
                    tick,
                    TransportProgressResult.Outcome.ALL_LEGS_COMPLETED,
                    0L,
                    tick.availableSeconds(),
                    false,
                    // Phase 4：ALL_LEGS_COMPLETED 是只读快照，不再次发出路段完成事件。
                    false
            );
        }
        AssignmentLeg leg = legs.get(currentLegIndex);

        Vehicle vehicle = assignment.getAssignedVehicle();
        if (vehicle == null) {
            throw new IllegalStateException("IN_PROGRESS assignment has no vehicle: " + assignmentId);
        }
        Vehicle.VehicleStatus expectedDrivingStatus = expectedDrivingStatus(leg);
        if(driverResources!=null) driverResources.requireExecutionDriver(assignment);
        Vehicle.VehicleStatus currentVehicleStatus = vehicle.getCurrentStatus();
        if (currentVehicleStatus != Vehicle.VehicleStatus.ORDER_DRIVING
                && currentVehicleStatus != Vehicle.VehicleStatus.TRANSPORT_DRIVING) {
            // Phase 4：装卸/等待/故障是合法暂停；不写 lastProcessedLoopIndex，同轮内仍可安全重试。
            return result(
                    assignment,
                    leg,
                    tick,
                    TransportProgressResult.Outcome.WAITING_FOR_DRIVING_STATE,
                    0L,
                    tick.availableSeconds(),
                    false,
                    false
            );
        }
        if (currentVehicleStatus != expectedDrivingStatus) {
            // Phase 4：行驶状态与冻结载货快照不一致是数据错位，必须失败封闭，不能静默算错指标。
            throw new IllegalStateException(
                    "Vehicle driving state does not match active leg load state: assignmentId=" + assignmentId
                            + ", legIndex=" + leg.getSequenceIndex()
                            + ", expected=" + expectedDrivingStatus
                            + ", actual=" + currentVehicleStatus
            );
        }

        // 休息覆盖一个完整仿真窗口。保持任务、路段及载荷，不产生行驶或能耗增量。
        if (driverConditions != null && driverConditions.resting(assignment, tick.tickStart())) {
            return result(assignment, leg, tick, TransportProgressResult.Outcome.WAITING_FOR_DRIVING_STATE,
                    0L, tick.availableSeconds(), false, false);
        }

        if (leg.getProgressStatus() == AssignmentLeg.ProgressStatus.PENDING
                && leg.getLoadState() == AssignmentLeg.LoadState.LOADED) {
            // Phase 4：载货路段第一次真正行驶时，由后端把货物从 LOADED 推进到 IN_TRANSIT。
            transportLifecycleService.markTransportStarted(
                    assignment,
                    tick.tickStart(),
                    "Phase7D TransportProgressService"
            );
        }

        long previousDrivingSeconds = leg.getExecutedDrivingSeconds();
        TransportProgressResult result = advanceCurrentLeg(assignment, legs, leg, tick, travelTimeFactor);
        // Phase 4：显式 save 保留清晰写入边界；@Version 拒绝重复请求的静默覆盖。
        assignmentLegRepository.save(leg);
        if (result.legCompleted()) {
            assignmentRepository.save(assignment);
            // Phase 4：方案 A 丢弃本 tick 剩余时间，因此下一动作从 tickEnd 开始，不偷用剩余秒数。
            transportLifecycleService.handleLegCompleted(
                    assignment,
                    leg,
                    vehicle,
                    tick.tickEnd(),
                    result.allLegsCompleted(),
                    "Phase7D TransportProgressService"
            );
        }
        if (driverConditions != null) {
            driverConditions.onProgress(assignment, leg, tick,
                    leg.getExecutedDrivingSeconds() - previousDrivingSeconds, result.legCompleted());
        }
        return result;
    }

    private TransportProgressResult advanceCurrentLeg(
            Assignment assignment,
            List<AssignmentLeg> legs,
            AssignmentLeg leg,
            SimulationTick tick,
            double travelTimeFactor
    ) {
        double plannedDistance = requirePlannedDistance(assignment.getId(), leg);
        long plannedSeconds = requirePlannedSeconds(assignment.getId(), leg);
        double executedDistance = leg.getExecutedDistanceMeters();
        long executedSeconds = leg.getExecutedDrivingSeconds();

        // Phase 3：零秒只能对应零距离；拒绝“零耗时瞬移”，避免产生无限速度和失真的评价指标。
        // Phase 3 二次修复：零耗时只允许数学上的零距离；不能用完成判定容差放行任何正距离“瞬移”。
        if (plannedSeconds == 0L && plannedDistance > 0.0) {
            throw new IllegalStateException(
                    "Positive-distance leg cannot have zero planned seconds: assignmentId="
                            + assignment.getId() + ", legIndex=" + leg.getSequenceIndex()
            );
        }
        if (!Double.isFinite(executedDistance)
                || executedDistance < 0.0
                || executedDistance > plannedDistance + 1.0e-6) {
            throw new IllegalStateException("Invalid executed distance before authoritative advancement");
        }

        ProgressSlice slice = plannedDistance == 0.0
                ? advanceZeroDistanceCompatibilityLeg(plannedSeconds, executedSeconds, tick.availableSeconds())
                : weatherEnvironmentService != null
                ? advanceWeatherDistanceLeg(leg, tick, plannedDistance, plannedSeconds, executedDistance)
                : advancePositiveDistanceLeg(
                        plannedDistance,
                        plannedSeconds,
                        executedDistance,
                        tick.availableSeconds(),
                        travelTimeFactor
                );
        long consumedSeconds = slice.consumedSeconds();
        long newExecutedSeconds = Math.addExact(executedSeconds, slice.drivingSeconds());
        boolean completed = slice.completed();
        double newExecutedDistance = slice.newExecutedDistanceMeters();
        // Phase 3 修复：累计距离的单调性不使用“允许回退”的浮点容差；哪怕极小回退也必须拒绝写库。
        if (newExecutedDistance < executedDistance) {
            throw new IllegalStateException("Authoritative advancement would move executed distance backwards");
        }

        LocalDateTime startedAt = leg.getStartedSimTime();
        if (startedAt == null) {
            // Phase 3：开始时间使用本轮仿真窗口起点，绝不读取系统墙上时间。
            startedAt = tick.tickStart();
            leg.setStartedSimTime(startedAt);
        }
        leg.setExecutedDrivingSeconds(newExecutedSeconds);
        leg.setExecutedDistanceMeters(newExecutedDistance);
        // Phase 8：必须使用本轮新增距离；累计距离若直接送入模型会在每轮重复计算历史排放。
        if(weatherEnvironmentService == null || plannedDistance == 0.0)
            updateEnergyEmissionFacts(leg, executedDistance, newExecutedDistance, travelTimeFactor);
        leg.setLastProcessedLoopIndex(tick.loopIndex());

        if (completed) {
            // Phase 3：完成时间只增加本路段实际消费秒数；方案 A 的剩余秒数不计入下一状态。
            leg.setCompletedSimTime(tick.tickStart().plusSeconds(consumedSeconds));
            leg.setProgressStatus(AssignmentLeg.ProgressStatus.COMPLETED);
            assignment.setCurrentLegIndex(assignment.getCurrentLegIndex() + 1);
        } else {
            leg.setProgressStatus(AssignmentLeg.ProgressStatus.RUNNING);
        }
        leg.validateExecutionState();

        long remainingTickSeconds = tick.availableSeconds() - consumedSeconds;
        boolean allLegsCompleted = completed && assignment.getCurrentLegIndex() == legs.size();
        if (allLegsCompleted) {
            // Phase 4：所有行驶路段完成只代表“已到达”；任务仍需经过后端 UNLOADING 才变为 COMPLETED。
            log.info(
                    "[Phase7D Progress] assignmentId={} finished all legs at loop={}, status={}, arrivalTime={}, travelTimeFactor={}",
                    assignment.getId(),
                    tick.loopIndex(),
                    assignment.getStatus(),
                    leg.getCompletedSimTime(),
                    travelTimeFactor
            );
        }

        return result(
                assignment,
                leg,
                tick,
                completed
                        ? TransportProgressResult.Outcome.LEG_COMPLETED
                        : TransportProgressResult.Outcome.ADVANCED,
                consumedSeconds,
                remainingTickSeconds,
                completed,
                allLegsCompleted
        );
    }

    private ProgressSlice advanceWeatherDistanceLeg(AssignmentLeg leg,SimulationTick tick,
            double plannedDistance,long plannedSeconds,double executedDistance) {
        var windows=weatherEnvironmentService.windows(tick.tickStart(),tick.tickEnd());
        if(transportRandomEventRepository!=null)windows=TransportImpactWindows.combine(windows,
                transportRandomEventRepository.findByRunId(weatherEnvironmentService.runId()),
                weatherEnvironmentService.runId(),leg.getAssignment().getId(),leg.getAssignment().getAssignedVehicle().getId());
        var integrated=WeatherDrivingIntegrator.integrate(plannedDistance,plannedSeconds,executedDistance,windows);
        int fragment=0;
        for(var increment:integrated.increments()) {
            double energyBefore=leg.getExecutedEnergyLiters(),emissionBefore=leg.getExecutedEmissionKg();
            updateEnergyEmissionFacts(leg,increment.previousDistance(),increment.distance(),increment.travelTimeFactor());
            if(executionSegments!=null) {
                var owner=leg.getAssignment().getAssignedVehicle();
                var row=new org.example.roadsimulation.entity.TransportExecutionSegment();
                row.setRunId(weatherEnvironmentService.runId());row.setAssignmentId(leg.getAssignment().getId());
                row.setLegId(leg.getId());row.setLoopIndex(tick.loopIndex());row.setFragmentIndex(fragment++);
                row.setVehicleId(owner.getId());row.setDriverId(leg.getAssignment().getAssignedDriver().getId());
                row.setFromSimTime(increment.from());row.setToSimTime(increment.to());
                row.setDistanceMeters(increment.distance()-increment.previousDistance());row.setDrivingSeconds(increment.seconds());
                row.setCapacityTonnes(owner.getMaxLoadCapacityTonnes());row.setLoadTonnes(leg.getCurrentLoadTonnes());
                row.setLoadState(leg.getLoadState());row.setTravelTimeFactor(increment.travelTimeFactor());
                row.setEnergyLiters(leg.getExecutedEnergyLiters()-energyBefore);row.setEmissionKg(leg.getExecutedEmissionKg()-emissionBefore);
                row.setEnergyValid(leg.getEnergyFactStatus()==AssignmentLeg.EnergyFactStatus.VALID);
                row.setEmissionModelId(leg.getEmissionModelId());
                row.setVehicleClassCode(row.isEnergyValid()?energyEmissionModel.resolveVehicleClass(owner.getMaxLoadCapacityTonnes()).code():null);
                executionSegments.save(row);
            }
        }
        return new ProgressSlice(integrated.consumedSeconds(),integrated.executedDistance(),integrated.completed(),
                integrated.increments().stream().mapToLong(WeatherDrivingIntegrator.Increment::seconds).sum());
    }

    private ProgressSlice advancePositiveDistanceLeg(
            double plannedDistance,
            long plannedSeconds,
            double executedDistance,
            long availableSeconds,
            double travelTimeFactor
    ) {
        // Phase 7D：正距离路段必须有正基准时长，否则无法定义正常环境下的基准速度。
        if (plannedSeconds <= 0L) {
            throw new IllegalStateException("Positive-distance leg requires positive planned seconds");
        }

        double remainingDistance = Math.max(plannedDistance - executedDistance, 0.0);
        double remainingBaselineSeconds = plannedSeconds * remainingDistance / plannedDistance;
        double actualSecondsToFinish = remainingBaselineSeconds * travelTimeFactor;
        if (!Double.isFinite(actualSecondsToFinish) || actualSecondsToFinish < 0.0) {
            throw new IllegalStateException("Environment-adjusted remaining driving time is invalid");
        }

        // Phase 7D：完成判定与持久化秒数使用同一整数化结果，避免浮点边界多跑或少跑一轮。
        long wholeSecondsToFinish = ceilToWholeSimulationSeconds(actualSecondsToFinish);
        boolean completed = wholeSecondsToFinish <= availableSeconds;
        long consumedSeconds = completed ? wholeSecondsToFinish : availableSeconds;

        double newExecutedDistance;
        if (completed) {
            // Phase 7D：完成仍精确落在冻结计划终点，实际秒数不再被截断回计划秒数。
            newExecutedDistance = plannedDistance;
        } else {
            double baselineSecondsCompleted = consumedSeconds / travelTimeFactor;
            double distanceIncrement = plannedDistance * baselineSecondsCompleted / plannedSeconds;
            newExecutedDistance = Math.min(plannedDistance, executedDistance + distanceIncrement);
        }
        return new ProgressSlice(consumedSeconds, newExecutedDistance, completed);
    }

    /**
     * Phase 8：能耗事实失败与运输推进隔离。非法容量、旧运行缺口或跨模型混用只将路段标为
     * INVALID，距离和生命周期仍按既有逻辑提交，评价层随后拒绝使用不完整的排放累计值。
     */
    private void updateEnergyEmissionFacts(
            AssignmentLeg leg,
            double previousExecutedDistanceMeters,
            double newExecutedDistanceMeters,
            double travelTimeFactor
    ) {
        double distanceDeltaMeters = newExecutedDistanceMeters - previousExecutedDistanceMeters;
        if (distanceDeltaMeters <= 0.0 || leg.getEnergyFactStatus() == AssignmentLeg.EnergyFactStatus.INVALID) {
            return;
        }
        // Phase 8：升级前已有实际距离无法还原每轮历史环境因子，禁止用当前因子回填旧里程。
        if (previousExecutedDistanceMeters > 0.0
                && leg.getEnergyFactStatus() == AssignmentLeg.EnergyFactStatus.PENDING) {
            leg.setEnergyFactStatus(AssignmentLeg.EnergyFactStatus.INVALID);
            log.warn("[Phase8 Energy] existing executed distance has no historical energy fact. legId={}", leg.getId());
            return;
        }

        try {
            Vehicle vehicle = executionSegments!=null ? leg.getAssignment().getAssignedVehicle() : leg.getVehicle();
            Double capacity = vehicle == null ? null : vehicle.getMaxLoadCapacityTonnes();
            if (capacity == null) {
                throw new IllegalArgumentException("vehicle capacity is missing");
            }
            VehicleEnergyEmissionModel.EnergyEmissionDelta delta = energyEmissionModel.calculateDelta(
                    distanceDeltaMeters,
                    capacity,
                    leg.getCurrentLoadTonnes(),
                    travelTimeFactor
            );
            if (leg.getEnergyFactStatus() == AssignmentLeg.EnergyFactStatus.VALID
                    && (!Objects.equals(leg.getEmissionModelId(), delta.modelId())
                    || (executionSegments==null && !Objects.equals(leg.getVehicleEmissionClassCode(), delta.vehicleClassCode())))) {
                // Phase 8：模型或档位发生变化时不能把不同口径继续累加到同一个路段。
                leg.setEnergyFactStatus(AssignmentLeg.EnergyFactStatus.INVALID);
                log.warn("[Phase8 Energy] model or vehicle class changed during one leg. legId={}", leg.getId());
                return;
            }
            leg.setEmissionModelId(delta.modelId());
            String previousClass=leg.getVehicleEmissionClassCode();
            leg.setVehicleEmissionClassCode(executionSegments!=null && previousClass!=null && !previousClass.equals(delta.vehicleClassCode())
                    ? "MULTIPLE" : delta.vehicleClassCode());
            leg.setExecutedEnergyLiters(leg.getExecutedEnergyLiters() + delta.energyLiters());
            leg.setExecutedEmissionKg(leg.getExecutedEmissionKg() + delta.emissionKg());
            leg.setEnergyFactStatus(AssignmentLeg.EnergyFactStatus.VALID);
        } catch (RuntimeException ex) {
            // Phase 8：评价事实异常不得反向导致车辆停止、路段回退或任务失败。
            leg.setEnergyFactStatus(AssignmentLeg.EnergyFactStatus.INVALID);
            log.warn("[Phase8 Energy] energy fact rejected without blocking transport. legId={}, reason={}",
                    leg.getId(), ex.getMessage());
        }
    }

    private ProgressSlice advanceZeroDistanceCompatibilityLeg(
            long plannedSeconds,
            long executedSeconds,
            long availableSeconds
    ) {
        // Phase 7D：零距离正耗时是旧数据兼容的“时间型路段”，不代表道路行驶，故不套用环境因子。
        if (executedSeconds > plannedSeconds) {
            throw new IllegalStateException("Zero-distance compatibility leg exceeds planned seconds");
        }
        long remainingSeconds = plannedSeconds - executedSeconds;
        long consumedSeconds = Math.min(availableSeconds, remainingSeconds);
        return new ProgressSlice(consumedSeconds, 0.0, consumedSeconds == remainingSeconds);
    }

    private long ceilToWholeSimulationSeconds(double seconds) {
        if (!Double.isFinite(seconds) || seconds < 0.0 || seconds > Long.MAX_VALUE) {
            throw new IllegalStateException("Environment-adjusted completion time is outside long-second range");
        }
        long floor = (long) Math.floor(seconds);
        // Phase 7D：吸收浮点乘除在整数秒附近产生的极小尾差，同时绝不把真实小数秒向下截断。
        if (seconds - floor <= 1.0e-9) {
            return floor;
        }
        return Math.addExact(floor, 1L);
    }

    private List<AssignmentLeg> orderedAndValidatedLegs(Long assignmentId) {
        List<AssignmentLeg> legs = assignmentLegRepository.findByAssignmentIdOrderBySequenceIndexAsc(assignmentId);
        if (legs == null || legs.isEmpty()) {
            throw new IllegalStateException("Assignment has no planned legs: " + assignmentId);
        }
        List<AssignmentLeg> ordered = new ArrayList<>(legs);
        ordered.sort(Comparator.comparing(AssignmentLeg::getSequenceIndex, Comparator.nullsLast(Integer::compareTo)));
        for (int index = 0; index < ordered.size(); index++) {
            AssignmentLeg leg = ordered.get(index);
            // Phase 3：方案 A 使用 currentLegIndex 直接寻址，因此序号必须从零连续且实体归属正确。
            if (leg == null || !Objects.equals(leg.getSequenceIndex(), index)) {
                throw new IllegalStateException(
                        "Assignment legs must use contiguous zero-based sequence indexes: assignmentId=" + assignmentId
                );
            }
            if (leg.getAssignment() != null && leg.getAssignment().getId() != null
                    && !assignmentId.equals(leg.getAssignment().getId())) {
                throw new IllegalStateException("Assignment leg belongs to another assignment: legId=" + leg.getId());
            }
        }
        return ordered;
    }

    /**
     * Phase 3 修复：校验 currentLegIndex 是“已完成前缀”与“未完成后缀”的唯一分界。
     * 这可阻止游标越过未完成路段、指向已完成路段，或在全完成游标下遗留未完成路段。
     */
    private void validateLegCursorState(Long assignmentId, List<AssignmentLeg> legs, int currentLegIndex) {
        if (currentLegIndex < 0 || currentLegIndex > legs.size()) {
            throw new IllegalStateException(
                    "currentLegIndex is outside assignment legs: assignmentId=" + assignmentId
                            + ", currentLegIndex=" + currentLegIndex + ", legCount=" + legs.size()
            );
        }

        for (int index = 0; index < legs.size(); index++) {
            AssignmentLeg.ProgressStatus status = legs.get(index).getProgressStatus();
            if (index < currentLegIndex && status != AssignmentLeg.ProgressStatus.COMPLETED) {
                throw new IllegalStateException(
                        "currentLegIndex skips an unfinished leg: assignmentId=" + assignmentId
                                + ", currentLegIndex=" + currentLegIndex + ", legIndex=" + index
                );
            }
            if (index == currentLegIndex && status == AssignmentLeg.ProgressStatus.COMPLETED) {
                throw new IllegalStateException(
                        "currentLegIndex points to an already completed leg: assignmentId=" + assignmentId
                                + ", currentLegIndex=" + currentLegIndex
                );
            }
            if (index > currentLegIndex && status != AssignmentLeg.ProgressStatus.PENDING) {
                throw new IllegalStateException(
                        "A future leg contains premature progress: assignmentId=" + assignmentId
                                + ", currentLegIndex=" + currentLegIndex + ", legIndex=" + index
                );
            }
        }
    }

    private double requirePlannedDistance(Long assignmentId, AssignmentLeg leg) {
        Double value = leg.getPlannedDistanceMeters();
        if (value == null || !Double.isFinite(value) || value < 0.0) {
            throw new IllegalStateException(
                    "Invalid planned distance: assignmentId=" + assignmentId + ", value=" + value
            );
        }
        return value;
    }

    private long requirePlannedSeconds(Long assignmentId, AssignmentLeg leg) {
        Long value = leg.getPlannedDrivingSeconds();
        if (value == null || value < 0L) {
            throw new IllegalStateException(
                    "Invalid planned seconds: assignmentId=" + assignmentId + ", value=" + value
            );
        }
        return value;
    }

    private TransportProgressResult result(
            Assignment assignment,
            AssignmentLeg leg,
            SimulationTick tick,
            TransportProgressResult.Outcome outcome,
            long consumedSeconds,
            long remainingSeconds,
            boolean legCompleted,
            boolean allLegsCompleted
    ) {
        return new TransportProgressResult(
                assignment.getId(),
                leg == null ? null : leg.getId(),
                leg == null ? null : leg.getSequenceIndex(),
                tick.loopIndex(),
                outcome,
                consumedSeconds,
                remainingSeconds,
                legCompleted,
                allLegsCompleted,
                null
        );
    }

    /**
     * Phase 4：行驶状态由当前路段的冻结载货快照唯一派生，不使用可变的实时载重猜测历史语义。
     */
    private Vehicle.VehicleStatus expectedDrivingStatus(AssignmentLeg leg) {
        if (leg.getLoadState() == AssignmentLeg.LoadState.EMPTY) {
            return Vehicle.VehicleStatus.ORDER_DRIVING;
        }
        if (leg.getLoadState() == AssignmentLeg.LoadState.LOADED) {
            return Vehicle.VehicleStatus.TRANSPORT_DRIVING;
        }
        throw new IllegalStateException("Active assignment leg has no load state: legId=" + leg.getId());
    }

    private double resolveTravelTimeFactor(SimulationTick tick) {
        requireTick(tick);
        if (weatherEnvironmentService != null) {
            return requireTravelTimeFactor(1 / weatherEnvironmentService.averageSpeedFactor(
                    tick.tickStart(), tick.tickEnd()));
        }
        if (environmentScenarioService == null) {
            // Phase 7D：旧四参数测试构造器保持 factor=1 基线；生产构造器必须注入环境服务。
            return 1.0;
        }

        EnvironmentScenarioSnapshot snapshot = environmentScenarioService.snapshotFor(tick);
        if (snapshot == null
                || snapshot.loopIndex() != tick.loopIndex()
                || !snapshot.validFrom().equals(tick.tickStart())
                || !snapshot.validTo().equals(tick.tickEnd())) {
            throw new IllegalStateException("Environment snapshot does not match current progress tick");
        }
        if (!snapshot.progressInfluenceEnabled()) {
            // Phase 7D：生产推进不得把 Shadow 快照静默当作 factor=1，否则评价与执行会再次分叉。
            throw new IllegalStateException("Environment snapshot is not enabled for transport progress");
        }
        return requireTravelTimeFactor(snapshot.travelTimeFactor());
    }

    private double requireTravelTimeFactor(double travelTimeFactor) {
        if (!Double.isFinite(travelTimeFactor) || travelTimeFactor <= 0.0) {
            throw new IllegalStateException("travelTimeFactor must be positive and finite");
        }
        return travelTimeFactor;
    }

    private void requireTick(SimulationTick tick) {
        if (tick == null) {
            throw new IllegalArgumentException("simulation tick must not be null");
        }
    }

    /** Phase 7D：单轮数学结果把实际消费秒数、累计距离和完成事件绑定为一个不可分对象。 */
    private record ProgressSlice(
            long consumedSeconds,
            double newExecutedDistanceMeters,
            boolean completed,
            long drivingSeconds
    ) {
        ProgressSlice(long consumedSeconds,double newExecutedDistanceMeters,boolean completed){
            this(consumedSeconds,newExecutedDistanceMeters,completed,consumedSeconds);
        }
    }
}
