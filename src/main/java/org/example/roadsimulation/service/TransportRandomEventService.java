package org.example.roadsimulation.service;

import org.example.roadsimulation.config.RandomEventProperties;
import org.example.roadsimulation.entity.Assignment;
import org.example.roadsimulation.entity.ShipmentItem;
import org.example.roadsimulation.entity.TransportRandomEvent;
import org.example.roadsimulation.entity.Vehicle;
import org.example.roadsimulation.entity.VehicleReplacementAttempt;
import org.example.roadsimulation.repository.AssignmentRepository;
import org.example.roadsimulation.repository.TransportRandomEventRepository;
import org.example.roadsimulation.repository.VehicleRepository;
import org.example.roadsimulation.repository.VehicleReplacementAttemptRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.Objects;

@Service
public class TransportRandomEventService {
    @org.springframework.beans.factory.annotation.Autowired
    private DriverConditionService driverConditions;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.roadsimulation.sandbox.optimization.PlanExecutionRuntime planExecution;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.example.roadsimulation.core.SimulationContext simulationClock;
    @org.springframework.beans.factory.annotation.Autowired
    private DriverResourceService driverResources;
    @PersistenceContext
    private EntityManager entityManager;
    @org.springframework.beans.factory.annotation.Autowired
    private DrivingProgressService drivingProgressService;
    @org.springframework.beans.factory.annotation.Autowired
    private WeatherEnvironmentService weatherEnvironmentService;
    @org.springframework.beans.factory.annotation.Autowired
    private BreakdownDecisionPolicy breakdownDecisionPolicy;
    @org.springframework.beans.factory.annotation.Autowired
    private VehicleReplacementAttemptRepository replacementAttemptRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ManualReplacementStore manualReplacementStore;
    private static final int MIN_MANUAL_DURATION_MINUTES = 30;
    private static final int MAX_MANUAL_DURATION_MINUTES = 240;

    private final TransportRandomEventRepository eventRepository;
    private final VehicleRepository vehicleRepository;
    private final AssignmentRepository assignmentRepository;
    private final RandomEventDecisionPolicy decisionPolicy;
    private final RandomEventProperties properties;

    public TransportRandomEventService(
            TransportRandomEventRepository eventRepository,
            VehicleRepository vehicleRepository,
            AssignmentRepository assignmentRepository,
            RandomEventDecisionPolicy decisionPolicy,
            RandomEventProperties properties
    ) {
        this.eventRepository = eventRepository;
        this.vehicleRepository = vehicleRepository;
        this.assignmentRepository = assignmentRepository;
        this.decisionPolicy = decisionPolicy;
        this.properties = properties;
    }

    @Transactional
    public void tick(LocalDateTime simNow, int minutesPerLoop, int loopCount) {
        Set<Long> resolvedVehicleIds = resolveDueEvents(simNow);
        var frozen=frozenConfiguration();
        if (!(frozen==null?properties.isEnabled():frozen.enabled())) {
            return;
        }
        if (!(frozen==null?properties.isAutoEnabled():frozen.autoEnabled())) {
            return;
        }

        assignmentRepository.findActiveAssignments().stream()
                .filter(this::isEligibleAssignment)
                .sorted(Comparator.comparing(a -> a.getAssignedVehicle().getId()))
                .filter(assignment -> !resolvedVehicleIds.contains(assignment.getAssignedVehicle().getId()))
                .forEach(assignment -> tryAutoTrigger(assignment, simNow, minutesPerLoop, loopCount));
    }

    @Transactional
    public TransportRandomEvent triggerManually(
            TransportRandomEvent.EventType eventType,
            Long vehicleId,
            Integer durationMinutes,
            LocalDateTime simNow
    ) {
        return triggerManually(eventType, vehicleId, durationMinutes, null, null, null, null, simNow);
    }

    public TransportRandomEvent triggerManually(TransportRandomEvent.EventType eventType, Long vehicleId,
            TransportRandomEvent.BreakdownLevel level, Integer rescueWaitMinutes, Integer repairMinutes, LocalDateTime simNow) {
        return triggerManually(eventType, vehicleId, null, level, rescueWaitMinutes, repairMinutes, null, simNow);
    }

    @Transactional
    public TransportRandomEvent triggerManually(TransportRandomEvent.EventType eventType, Long vehicleId,
            Integer durationMinutes, TransportRandomEvent.BreakdownLevel level, Integer rescueWaitMinutes,
            Integer repairMinutes, LocalDateTime simNow) {
        return triggerManually(eventType,vehicleId,durationMinutes,level,rescueWaitMinutes,repairMinutes,null,simNow);
    }

    @Transactional
    public TransportRandomEvent triggerManually(TransportRandomEvent.EventType eventType, Long vehicleId,
            Integer durationMinutes, TransportRandomEvent.BreakdownLevel level, Integer rescueWaitMinutes,
            Integer repairMinutes, Integer replacementWaitMinutes, LocalDateTime simNow) {
        if (eventType == null || vehicleId == null || simNow == null) {
            throw new IllegalArgumentException("eventType, vehicleId and simNow are required");
        }
        boolean v2=level!=null||rescueWaitMinutes!=null||repairMinutes!=null||replacementWaitMinutes!=null;
        boolean replacement=level==TransportRandomEvent.BreakdownLevel.REPLACEMENT_REQUIRED;
        if(eventType==TransportRandomEvent.EventType.TRAFFIC_CONGESTION && v2)
            throw new IllegalArgumentException("congestion cannot use breakdown fields");
        if(v2 && eventType!=TransportRandomEvent.EventType.VEHICLE_BREAKDOWN)
            throw new IllegalArgumentException("breakdown fields require VEHICLE_BREAKDOWN");
        if(v2 && durationMinutes!=null) throw new IllegalArgumentException("durationMinutes cannot be combined with breakdown fields");
        if(v2 && level==null) throw new IllegalArgumentException("breakdownLevel is required for breakdown-v2");
        if(replacement && (rescueWaitMinutes!=null||repairMinutes!=null))
            throw new IllegalArgumentException("replacement breakdown forbids rescueWaitMinutes and repairMinutes");
        if(!replacement && replacementWaitMinutes!=null)
            throw new IllegalArgumentException("replacementWaitMinutes requires REPLACEMENT_REQUIRED");
        int replacementWait=replacement?(replacementWaitMinutes==null?60:replacementWaitMinutes):0;
        if(replacement && (replacementWait<30||replacementWait>180))
            throw new IllegalArgumentException("replacementWaitMinutes must be between 30 and 180");
        int wait=v2&&!replacement?(rescueWaitMinutes==null?(level==TransportRandomEvent.BreakdownLevel.MINOR?0:30):rescueWaitMinutes):0;
        int repair=v2&&!replacement?(repairMinutes==null?(level==TransportRandomEvent.BreakdownLevel.MINOR?60:90):repairMinutes):0;
        if(v2&&!replacement) validateBreakdown(level,wait,repair);
        int effectiveDuration = replacement?replacementWait:(v2?wait+repair:(durationMinutes == null ? defaultDuration(eventType) : durationMinutes));
        validateManualDuration(effectiveDuration);
        var frozen=frozenConfiguration();
        if (!(frozen==null?properties.isEnabled():frozen.enabled())) {
            throw new IllegalStateException("random events are disabled");
        }
        Vehicle vehicle = vehicleRepository.findByIdForUpdate(vehicleId)
                .orElseThrow(() -> new IllegalArgumentException("vehicle not found: " + vehicleId));
        Assignment assignment = assignmentRepository.findActiveAssignmentByVehicle(vehicleId)
                .orElseThrow(() -> new IllegalArgumentException("vehicle has no active assignment: " + vehicleId));
        if(assignment.getStatus()!=Assignment.AssignmentStatus.ASSIGNED&&assignment.getStatus()!=Assignment.AssignmentStatus.IN_PROGRESS)
            throw new IllegalStateException("assignment is not active: "+assignment.getStatus());
        if (driverConditions != null && driverConditions.resting(assignment, simNow)) {
            throw new IllegalStateException("司机正在停车休息");
        }
        if (!isDriving(vehicle)) {
            throw new IllegalStateException("vehicle is not in a driving state: " + vehicle.getCurrentStatus());
        }
        if (eventRepository.findFirstByVehicleIdAndStatus(vehicleId, TransportRandomEvent.EventStatus.ACTIVE).isPresent()) {
            throw new IllegalStateException("vehicle already has an active random event: " + vehicleId);
        }
        double speedFactor = eventType == TransportRandomEvent.EventType.TRAFFIC_CONGESTION
                ? (frozen==null?properties.getCongestion().getSpeedFactor():frozen.congestion().speedFactor())
                : 0.0;
        TransportRandomEvent event=createEvent(eventType, vehicle, assignment, effectiveDuration, speedFactor,
                TransportRandomEvent.TriggerSource.MANUAL, simNow,
                frozen==null?properties.getSeed():Long.parseLong(frozen.rootSeed()));
        if (v2) {
            if(replacement) applyReplacementMetadata(event,vehicle,assignment,replacementWait,simNow);
            else applyBreakdownMetadata(event, level, wait, repair, simNow);
            event=eventRepository.save(event);
            if(replacement) tryReserveReplacement(event,simNow);
        }
        return event;
    }

    @Transactional(readOnly = true)
    public boolean isTransitionBlocked(Long vehicleId, LocalDateTime simNow) {
        if (vehicleId == null || simNow == null) {
            return false;
        }
        Optional<TransportRandomEvent> direct=eventRepository.findFirstByVehicleIdAndStatus(vehicleId, TransportRandomEvent.EventStatus.ACTIVE);
        Optional<TransportRandomEvent> active=direct.isPresent()?direct:eventRepository.findByStatus(TransportRandomEvent.EventStatus.ACTIVE).stream()
                .filter(e->Objects.equals(e.getReplacementVehicleId(),vehicleId)).findFirst();
        return active
                .filter(event -> !manualMapHandoff(event))
                .filter(event -> !authoritativeMode() && (drivingProgressService == null || !drivingProgressService.enabled())
                        || event.getEventType() == TransportRandomEvent.EventType.VEHICLE_BREAKDOWN)
                .filter(event -> event.getEventType() == TransportRandomEvent.EventType.VEHICLE_BREAKDOWN
                        || event.getPlannedEndTime()==null || event.getPlannedEndTime().isAfter(simNow))
                .isPresent();
    }

    @Transactional(readOnly = true)
    public List<TransportRandomEvent> getActiveEvents() {
        return eventRepository.findByStatus(TransportRandomEvent.EventStatus.ACTIVE).stream()
                .filter(event -> !manualMapHandoff(event)).toList();
    }

    @Transactional(readOnly = true)
    public List<TransportRandomEvent> getHistory(int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        return eventRepository.findAllByOrderByStartTimeDesc(PageRequest.of(0, safeLimit));
    }

    @Transactional
    public void deleteAllEvents() {
        eventRepository.deleteAllInBatch();
    }

    private Set<Long> resolveDueEvents(LocalDateTime simNow) {
        Set<Long> resolvedVehicleIds = new HashSet<>();
        for (TransportRandomEvent event : eventRepository.findByStatus(TransportRandomEvent.EventStatus.ACTIVE).stream()
                .sorted(Comparator.comparing(TransportRandomEvent::getId,Comparator.nullsLast(Long::compareTo))).toList()) {
            if (event.getStatus() != TransportRandomEvent.EventStatus.ACTIVE || manualMapHandoff(event)) {
                continue;
            }
            if(event.getBreakdownLevel()==TransportRandomEvent.BreakdownLevel.REPLACEMENT_REQUIRED){
                processReplacement(event,simNow);
                if(event.getStatus()==TransportRandomEvent.EventStatus.RESOLVED)resolvedVehicleIds.add(event.getVehicleId());
                continue;
            }
            if(event.getBreakdownRuleVersion()!=null && event.getEventType()==TransportRandomEvent.EventType.VEHICLE_BREAKDOWN
                    && !simNow.isBefore(event.getRepairStartTime()) && simNow.isBefore(event.getPlannedEndTime())) {
                event.setBreakdownPhase(TransportRandomEvent.BreakdownPhase.REPAIRING);
            }
            if (event.getPlannedEndTime().isAfter(simNow)) {
                event.setDelaySeconds(elapsedSeconds(event.getStartTime(), simNow));
                eventRepository.save(event);
                continue;
            }
            resolveEvent(event, simNow);
            resolvedVehicleIds.add(event.getVehicleId());
        }
        return resolvedVehicleIds;
    }

    private boolean manualMapHandoff(TransportRandomEvent event) {
        return ManualReplacementService.RULE.equals(event.getBreakdownRuleVersion());
    }

    private void resolveEvent(TransportRandomEvent event, LocalDateTime simNow) {
        event.setStatus(TransportRandomEvent.EventStatus.RESOLVED);
        event.setResolvedTime(event.getPlannedEndTime());
        event.setDelaySeconds(elapsedSeconds(event.getStartTime(), event.getPlannedEndTime()));
        Vehicle vehicle = vehicleRepository.findByIdForUpdate(event.getVehicleId()).orElse(null);
        if (event.getEventType() == TransportRandomEvent.EventType.VEHICLE_BREAKDOWN && vehicle == null) {
            event.setRecoveryOutcome("VEHICLE_MISSING");
        }
        if (event.getEventType() == TransportRandomEvent.EventType.VEHICLE_BREAKDOWN
                && event.getPreviousVehicleStatus() != null
                && vehicle != null) {
            String guardFailure=recoveryGuardFailure(event,vehicle);
            if(guardFailure==null) vehicle.transitionToStatus(
                    event.getPreviousVehicleStatus(),
                    simNow,
                    Duration.ofSeconds(Math.max(0L, Optional.ofNullable(event.getRemainingStatusSeconds()).orElse(0L)))
            );
            if(guardFailure==null&&authoritativeMode())vehicle.transitionToStatus(
                    event.getPreviousVehicleStatus(),event.getPlannedEndTime(),Duration.ZERO);
            if(guardFailure==null && !authoritativeMode() && drivingProgressService != null && drivingProgressService.enabled()) {
                var progress = drivingProgressService.latest(vehicle.getId());
                if (progress != null && java.util.Objects.equals(progress.getAssignmentId(), event.getAssignmentId())) {
                    vehicle.setStatusStartTime(progress.getPhaseStart());
                    vehicle.setStatusDuration(Duration.ofSeconds((long) progress.getInitialWorkSeconds()));
                }
            }
            if(guardFailure==null) vehicleRepository.save(vehicle);
            event.setRecoveryOutcome(guardFailure==null?"RESTORED":guardFailure);
        }
        if(event.getBreakdownRuleVersion()!=null){event.setBreakdownPhase(TransportRandomEvent.BreakdownPhase.RECOVERED);event.setRecoveryProcessedTime(simNow);}
        eventRepository.save(event);
    }

    private long elapsedSeconds(LocalDateTime startTime, LocalDateTime simNow) {
        if (startTime == null || simNow == null) {
            return 0L;
        }
        return Math.max(0L, Duration.between(startTime, simNow).getSeconds());
    }

    private FrozenTransportEventConfiguration frozenConfiguration(){
        return weatherEnvironmentService==null?null:weatherEnvironmentService.eventConfiguration();
    }

    /** Observe recoveries up to the end of this window before authoritative integration. */
    @Transactional
    public void settleDueEvents(LocalDateTime simNow) {
        resolveDueEvents(simNow);
    }

    private boolean authoritativeMode(){return frozenConfiguration()!=null;}

    private void tryAutoTrigger(Assignment assignment,LocalDateTime simNow,int minutesPerLoop,int loopCount){
        if (driverConditions != null && driverConditions.resting(assignment, simNow)) return;
        Long vehicleId=assignment.getAssignedVehicle().getId();
        Vehicle vehicle=vehicleRepository.findByIdForUpdate(vehicleId).orElse(null);
        if(!isDriving(vehicle)||eventRepository.findFirstByVehicleIdAndStatus(vehicleId,
                TransportRandomEvent.EventStatus.ACTIVE).isPresent())return;
        var frozen=frozenConfiguration();
        if(frozen!=null&&eventRepository.existsByRunIdAndVehicleIdAndTriggerLoopIndex(
                weatherEnvironmentService.runId(),vehicleId,loopCount))return;
        var congestion=properties.getCongestion();var breakdown=properties.getBreakdown();
        var decision=frozen!=null?decisionPolicy.decide(frozen,loopCount,vehicleId,minutesPerLoop)
                :decisionPolicy.decide(properties.getSeed(),loopCount,vehicleId,minutesPerLoop,
                        congestion.getHourlyProbability(),breakdown.getHourlyProbability(),
                        congestion.getMinDurationMinutes(),congestion.getMaxDurationMinutes(),
                        breakdown.getMinDurationMinutes(),breakdown.getMaxDurationMinutes(),congestion.getSpeedFactor());
        long seed=frozen==null?properties.getSeed():Long.parseLong(frozen.rootSeed());
        decision.ifPresent(chosen->{
            var policy=frozen!=null?frozen.breakdownPolicy()
                    :(weatherEnvironmentService==null?null:weatherEnvironmentService.breakdownPolicy());
            TransportRandomEvent event;
            if(chosen.eventType()==TransportRandomEvent.EventType.VEHICLE_BREAKDOWN&&policy!=null){
                var detail=frozen==null?breakdownDecisionPolicy.decide(seed,loopCount,vehicleId,policy)
                        :breakdownDecisionPolicy.decide(frozen.rootSeed(),loopCount,vehicleId,policy);
                int duration=detail.level()==TransportRandomEvent.BreakdownLevel.REPLACEMENT_REQUIRED
                        ?detail.replacementWaitMinutes():detail.rescueWaitMinutes()+detail.repairMinutes();
                event=createEvent(chosen.eventType(),vehicle,assignment,duration,0,
                        TransportRandomEvent.TriggerSource.AUTO,simNow,seed);
                if(detail.level()==TransportRandomEvent.BreakdownLevel.REPLACEMENT_REQUIRED){
                    applyReplacementMetadata(event,vehicle,assignment,detail.replacementWaitMinutes(),simNow);
                    event=eventRepository.save(event);tryReserveReplacement(event,simNow);
                }else{
                    applyBreakdownMetadata(event,detail.level(),detail.rescueWaitMinutes(),detail.repairMinutes(),simNow);
                    event.setBreakdownRuleVersion(policy.version());
                }
            }else event=createEvent(chosen.eventType(),vehicle,assignment,chosen.durationMinutes(),chosen.speedFactor(),
                    TransportRandomEvent.TriggerSource.AUTO,simNow,seed);
            if(frozen!=null){
                event.setTriggerLoopIndex(loopCount);
                event.setRandomProtocolId(org.example.roadsimulation.sandbox.random.SandboxRandomProtocol.PROTOCOL_ID);
                eventRepository.save(event);
            }else if(policy!=null&&chosen.eventType()==TransportRandomEvent.EventType.VEHICLE_BREAKDOWN
                    &&event.getBreakdownLevel()!=TransportRandomEvent.BreakdownLevel.REPLACEMENT_REQUIRED){
                eventRepository.save(event);
            }
        });
    }

    private TransportRandomEvent createEvent(
            TransportRandomEvent.EventType eventType,
            Vehicle vehicle,
            Assignment assignment,
            int durationMinutes,
            double speedFactor,
            TransportRandomEvent.TriggerSource source,
            LocalDateTime simNow,
            long seed
    ) {
        org.example.roadsimulation.entity.DrivingProgress settledProgress = authoritativeMode() || drivingProgressService == null
                ? null : drivingProgressService.settle(vehicle, simNow);
        if (source == TransportRandomEvent.TriggerSource.MANUAL && weatherEnvironmentService != null)
            weatherEnvironmentService.manualIntervention();
        TransportRandomEvent event = new TransportRandomEvent();
        event.setRunId(weatherEnvironmentService == null ? null : weatherEnvironmentService.runId());
        event.setEventType(eventType);
        event.setStatus(TransportRandomEvent.EventStatus.ACTIVE);
        event.setTriggerSource(source);
        event.setVehicleId(vehicle.getId());
        event.setLicensePlate(vehicle.getLicensePlate());
        event.setAssignmentId(assignment.getId());
        event.setStartTime(simNow);
        event.setPlannedEndTime(simNow.plusMinutes(durationMinutes));
        event.setSpeedFactor(speedFactor);
        event.setRandomSeed(seed);
        event.setDelaySeconds(0L);
        event.setDescription(eventType == TransportRandomEvent.EventType.TRAFFIC_CONGESTION
                ? "交通拥堵，车辆减速行驶"
                : "车辆故障，等待维修恢复");

        if (eventType == TransportRandomEvent.EventType.VEHICLE_BREAKDOWN) {
            event.setPreviousVehicleStatus(vehicle.getCurrentStatus());
            LocalDateTime statusEndTime = vehicle.getStatusEndTime();
            long remainingSeconds = statusEndTime == null
                    ? 0L
                    : Math.max(0L, Duration.between(simNow, statusEndTime).getSeconds());
            event.setRemainingStatusSeconds(remainingSeconds);
            event.setOriginalAssignmentStatus(assignment.getStatus());
            event.setOriginalLegIndex(authoritativeMode()?assignment.getCurrentLegIndex()
                    :settledProgress == null ? assignment.getCurrentActionIndex() : settledProgress.getLegIndex());
            event.setOriginalDrivingPhaseKey(settledProgress == null ? null : settledProgress.getPhaseKey());
            if(authoritativeMode())event.setOriginalDrivingPhaseKey("master-leg:"+assignment.getCurrentLegIndex());
            vehicle.transitionToStatus(Vehicle.VehicleStatus.BREAKDOWN, simNow, Duration.ofMinutes(durationMinutes));
            vehicleRepository.save(vehicle);
        }
        return eventRepository.save(event);
    }

    private boolean isEligibleAssignment(Assignment assignment) {
        return assignment != null
                && assignment.getAssignedVehicle() != null
                && assignment.getAssignedVehicle().getId() != null
                && isDriving(assignment.getAssignedVehicle());
    }

    private boolean isDriving(Vehicle vehicle) {
        return vehicle != null && (vehicle.getCurrentStatus() == Vehicle.VehicleStatus.ORDER_DRIVING
                || vehicle.getCurrentStatus() == Vehicle.VehicleStatus.TRANSPORT_DRIVING);
    }

    private int defaultDuration(TransportRandomEvent.EventType eventType) {
        var frozen=frozenConfiguration();
        if(frozen!=null)return (eventType==TransportRandomEvent.EventType.TRAFFIC_CONGESTION
                ?frozen.congestion():frozen.breakdown()).minDurationMinutes();
        RandomEventProperties.EventSettings settings = eventType == TransportRandomEvent.EventType.TRAFFIC_CONGESTION
                ? properties.getCongestion()
                : properties.getBreakdown();
        return settings.getMinDurationMinutes();
    }

    private void validateManualDuration(int durationMinutes) {
        if (durationMinutes < MIN_MANUAL_DURATION_MINUTES || durationMinutes > MAX_MANUAL_DURATION_MINUTES) {
            throw new IllegalArgumentException("durationMinutes must be between 30 and 240");
        }
    }

    private void validateBreakdown(TransportRandomEvent.BreakdownLevel level,int wait,int repair){
        if(repair<30||repair>180||wait<0||wait>180||wait+repair>240||
                (level==TransportRandomEvent.BreakdownLevel.MINOR&&wait!=0)||
                (level==TransportRandomEvent.BreakdownLevel.ASSISTANCE_REQUIRED&&wait<30))
            throw new IllegalArgumentException("invalid breakdown phase durations");
    }

    private void applyBreakdownMetadata(TransportRandomEvent event, TransportRandomEvent.BreakdownLevel level,
            int rescueWaitMinutes, int repairMinutes, LocalDateTime simNow) {
        event.setBreakdownLevel(level);
        event.setBreakdownPhase(rescueWaitMinutes == 0
                ? TransportRandomEvent.BreakdownPhase.REPAIRING
                : TransportRandomEvent.BreakdownPhase.WAITING_RESCUE);
        event.setRescueWaitMinutes(rescueWaitMinutes);
        event.setRepairMinutes(repairMinutes);
        event.setRepairStartTime(simNow.plusMinutes(rescueWaitMinutes));
        event.setBreakdownRuleVersion(BreakdownDecisionPolicy.VERSION);
    }

    public record RequiredCapacity(double load,double volume) {}
    public record ReplacementRecoveryState(
            boolean replacementRecovery,
            Long replacementEventId,
            Long originalVehicleId,
            Long currentOwnerVehicleId,
            boolean arrivalReady
    ) {
        private static final ReplacementRecoveryState NONE =
                new ReplacementRecoveryState(false,null,null,null,false);
    }

    @Transactional(readOnly=true)
    public ReplacementRecoveryState replacementRecoveryState(Assignment assignment){
        if(assignment==null||assignment.getId()==null||assignment.getAssignedVehicle()==null
                ||assignment.getAssignedVehicle().getId()==null)return ReplacementRecoveryState.NONE;
        List<TransportRandomEvent> events=eventRepository
                .findByAssignmentIdAndBreakdownLevelAndReplacementOutcomeOrderByIdDesc(
                        assignment.getId(),TransportRandomEvent.BreakdownLevel.REPLACEMENT_REQUIRED,"REPLACED");
        if(events==null||events.isEmpty())return ReplacementRecoveryState.NONE;
        TransportRandomEvent event=events.get(0);
        Long ownerId=assignment.getAssignedVehicle().getId();
        if(event.getStatus()!=TransportRandomEvent.EventStatus.RESOLVED
                ||!Objects.equals(event.getReplacementVehicleId(),ownerId))return ReplacementRecoveryState.NONE;
        boolean ordinary=assignment.getNodes()==null||assignment.getNodes().isEmpty();
        boolean backendArrivalNeeded=!authoritativeMode() && (drivingProgressService==null||!drivingProgressService.enabled());
        boolean ready=ordinary&&backendArrivalNeeded&&assignment.getStatus()==Assignment.AssignmentStatus.IN_PROGRESS
                &&assignment.getAssignedVehicle().getCurrentStatus()==Vehicle.VehicleStatus.UNLOADING;
        return new ReplacementRecoveryState(true,event.getId(),event.getVehicleId(),ownerId,ready);
    }

    public boolean isReplacementArrivalReady(Assignment assignment,Long replacementEventId){
        ReplacementRecoveryState state=replacementRecoveryState(assignment);
        return state.arrivalReady()&&Objects.equals(state.replacementEventId(),replacementEventId);
    }

    public static RequiredCapacity requiredCapacity(Vehicle vehicle,Assignment assignment){
        boolean nodeBased=assignment.getNodes()!=null&&!assignment.getNodes().isEmpty();
        boolean prePickup=!nodeBased&&vehicle.getCurrentStatus()==Vehicle.VehicleStatus.ORDER_DRIVING;
        double load=prePickup?0:Math.max(0,Optional.ofNullable(vehicle.getCurrentLoad()).orElse(0.0));
        double volume=prePickup?0:Math.max(0,Optional.ofNullable(vehicle.getCurrentVolumn()).orElse(0.0));
        double peakLoad=load,peakVolume=volume;
        if(nodeBased){
            for(var node:assignment.getNodes().stream().filter(n->n!=null&&!n.isCompleted())
                    .sorted(Comparator.comparing(n->n.getSequenceIndex(),Comparator.nullsLast(Integer::compareTo))).toList()){
                load=Math.max(0,load+Optional.ofNullable(node.getWeightDelta()).orElse(0.0));
                volume=Math.max(0,volume+Optional.ofNullable(node.getVolumeDelta()).orElse(0.0));
                peakLoad=Math.max(peakLoad,load);peakVolume=Math.max(peakVolume,volume);
            }
        }else if(assignment.getShipmentItems()!=null){
            // Legacy ordinary assignments have no node deltas.  Runtime load already owns
            // LOADED/IN_TRANSIT cargo, so only still-ASSIGNED items are future additions.
            for(ShipmentItem item:assignment.getShipmentItems()){
                if(item==null||item.getStatus()!=ShipmentItem.ShipmentItemStatus.ASSIGNED)continue;
                load+=Math.max(0,Optional.ofNullable(item.getWeight()).orElse(0.0));
                volume+=Math.max(0,Optional.ofNullable(item.getVolume()).orElse(0.0));
            }
            peakLoad=Math.max(peakLoad,load);peakVolume=Math.max(peakVolume,volume);
        }
        return new RequiredCapacity(peakLoad,peakVolume);
    }

    private void applyReplacementMetadata(TransportRandomEvent event,Vehicle original,Assignment assignment,
            int waitMinutes,LocalDateTime simNow){
        if(driverResources!=null) {
            driverResources.requireExecutionDriver(assignment);
            event.setOriginalDriverId(assignment.getAssignedDriver().getId());
        }
        RequiredCapacity required=requiredCapacity(original,assignment);
        event.setBreakdownLevel(TransportRandomEvent.BreakdownLevel.REPLACEMENT_REQUIRED);
        event.setBreakdownPhase(TransportRandomEvent.BreakdownPhase.WAITING_REPLACEMENT);
        event.setBreakdownRuleVersion(BreakdownDecisionPolicy.VERSION_V3);
        event.setReplacementWaitMinutes(waitMinutes);event.setRequiredLoad(required.load());event.setRequiredVolume(required.volume());
        event.setPlannedEndTime(null);event.setRepairStartTime(null);event.setRescueWaitMinutes(null);event.setRepairMinutes(null);
        event.setDescription("车辆报废，等待替换车辆");
        original.markScrapped(simNow);vehicleRepository.save(original);
    }

    private void processReplacement(TransportRandomEvent event,LocalDateTime simNow){
        if(event.getReplacementVehicleId()==null){tryReserveReplacement(event,simNow);return;}
        Vehicle candidate=vehicleRepository.findByIdForUpdate(event.getReplacementVehicleId()).orElse(null);
        if(candidate==null||candidate.getCurrentStatus()!=Vehicle.VehicleStatus.RESERVED_REPLACEMENT
                ||!Objects.equals(candidate.getReplacementReservationEventId(),event.getId())
                ||(driverResources!=null&&!driverResources.reservationValid(event.getReplacementDriverId(),event.getId(),candidate))){
            cancelAttempt(event,candidate,"REPLACEMENT_UNAVAILABLE",simNow);clearReservation(event);tryReserveReplacement(event,simNow);return;
        }
        if(simNow.isBefore(event.getReplacementReadyTime())){
            event.setDelaySeconds(elapsedSeconds(event.getStartTime(),simNow));eventRepository.save(event);return;
        }
        Vehicle original=vehicleRepository.findByIdForUpdate(event.getVehicleId()).orElse(null);
        Assignment assignment=assignmentRepository.findById(event.getAssignmentId()).orElse(null);
        String failure=replacementGuardFailure(event,original,candidate,assignment);
        if (failure == null && planExecution != null && planExecution.active()
                && !planExecution.canReplace(assignment.getId(),candidate,event.getRequiredLoad(),event.getRequiredVolume()))
            failure="PLAN_SPARE_NO_LONGER_ELIGIBLE";
        if(failure!=null){
            cancelAttempt(event,candidate,failure,simNow);resolveReplacementFailure(event,failure,simNow);return;
        }
        Vehicle.VehicleStatus restored=event.getPreviousVehicleStatus();
        if(driverResources!=null) driverResources.handoff(assignment,original,candidate,event.getOriginalDriverId(),
                event.getReplacementDriverId(),event.getId(),event.getReplacementReadyTime());
        original.removeAssignment(assignment);candidate.addAssignment(assignment);
        candidate.setCurrentPOI(original.getCurrentPOI());candidate.setCurrentLongitude(original.getCurrentLongitude());
        candidate.setCurrentLatitude(original.getCurrentLatitude());candidate.setCurrentLoad(original.getCurrentLoad());
        candidate.setCurrentVolumn(original.getCurrentVolumn());original.setCurrentLoad(0.0);original.setCurrentVolumn(0.0);
        candidate.activateReplacement(restored,event.getReplacementReadyTime(),
                Duration.ofSeconds(Math.max(0,Optional.ofNullable(event.getRemainingStatusSeconds()).orElse(0L))));
        assignmentRepository.save(assignment);vehicleRepository.save(original);vehicleRepository.save(candidate);
        if (planExecution != null && planExecution.active()) {
            long assignmentId=assignment.getId(), originalId=original.getId(), spareId=candidate.getId();
            var context=planExecution.state().task().plan().problem();
            int loop=simulationClock==null?Math.toIntExact(Math.min(context.totalLoops()-1,
                    Math.max(0,java.time.Duration.between(context.simulationStart(),simNow).getSeconds()/context.tickSeconds())))
                    :simulationClock.getLoopCount();
            var at=event.getReplacementReadyTime();
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { planExecution.handoff(assignmentId,originalId,spareId,loop,at); }
                    });
        }
        if(!authoritativeMode()&&drivingProgressService!=null&&drivingProgressService.enabled())
            drivingProgressService.transferAndSettle(original.getId(),candidate,assignment,event.getOriginalDrivingPhaseKey(),event.getReplacementReadyTime(),simNow);
        event.setStatus(TransportRandomEvent.EventStatus.RESOLVED);event.setBreakdownPhase(TransportRandomEvent.BreakdownPhase.REPLACED);
        event.setResolvedTime(event.getReplacementReadyTime());event.setReplacementProcessedTime(simNow);
        event.setReplacementOutcome("REPLACED");event.setDelaySeconds(elapsedSeconds(event.getStartTime(),event.getReplacementReadyTime()));
        replacementAttemptRepository.findFirstByEventIdAndStatusOrderByIdDesc(event.getId(),VehicleReplacementAttempt.AttemptStatus.RESERVED)
                .ifPresent(a->{a.setStatus(VehicleReplacementAttempt.AttemptStatus.COMPLETED);a.setOutcome("REPLACED");
                    a.setHandoffTime(event.getReplacementReadyTime());replacementAttemptRepository.save(a);});
        eventRepository.save(event);
    }

    private String replacementGuardFailure(TransportRandomEvent event,Vehicle original,Vehicle candidate,Assignment assignment){
        if(original==null)return "ORIGINAL_VEHICLE_MISSING";
        if(original.getCurrentStatus()!=Vehicle.VehicleStatus.SCRAPPED)return "ORIGINAL_STATUS_CHANGED";
        if(candidate==null||candidate.getCurrentStatus()!=Vehicle.VehicleStatus.RESERVED_REPLACEMENT
                ||!Objects.equals(candidate.getReplacementReservationEventId(),event.getId()))return "REPLACEMENT_UNAVAILABLE";
        if(assignment==null||assignment.getAssignedVehicle()==null||!Objects.equals(assignment.getAssignedVehicle().getId(),original.getId()))return "ASSIGNMENT_CHANGED";
        if(assignment.getStatus()!=Assignment.AssignmentStatus.ASSIGNED&&assignment.getStatus()!=Assignment.AssignmentStatus.IN_PROGRESS)return "ASSIGNMENT_STATUS_CHANGED";
        if(authoritativeMode()&&!Objects.equals(assignment.getCurrentLegIndex(),event.getOriginalLegIndex()))
            return "DRIVING_PHASE_CHANGED";
        if(driverResources!=null&&(assignment.getAssignedDriver()==null
                ||!Objects.equals(assignment.getAssignedDriver().getId(),event.getOriginalDriverId())))
            return "ORIGINAL_DRIVER_CHANGED";
        if(!authoritativeMode()&&drivingProgressService!=null&&drivingProgressService.enabled()
                &&!drivingProgressService.isTransferSourceValid(original.getId(),assignment,event.getOriginalDrivingPhaseKey()))return "DRIVING_PHASE_CHANGED";
        return null;
    }

    private void tryReserveReplacement(TransportRandomEvent event,LocalDateTime simNow){
        if(event.getStatus()!=TransportRandomEvent.EventStatus.ACTIVE||event.getReplacementVehicleId()!=null)return;
        Comparator<Vehicle> order=Comparator
                .comparingDouble((Vehicle v)->v.getMaxLoadCapacity()-event.getRequiredLoad())
                .thenComparingDouble(v->v.getCargoVolume()-event.getRequiredVolume())
                .thenComparing(Vehicle::getId);
        var held = manualReplacementStore == null ? Set.<Long>of() : manualReplacementStore.heldVehicleIds();
        for(Vehicle listed:vehicleRepository.findByCurrentStatus(Vehicle.VehicleStatus.IDLE).stream()
                .filter(v->!held.contains(v.getId()) && eligibleCandidate(v,event)).sorted(order).toList()){
            if(vehicleRepository.reserveReplacementIfIdle(listed.getId(),event.getId(),simNow)!=1)continue;
            Vehicle candidate=vehicleRepository.findByIdForUpdate(listed.getId()).orElse(null);
            if(candidate!=null)entityManager.refresh(candidate,LockModeType.PESSIMISTIC_WRITE);
            if(!eligibleReservedCandidate(candidate,event)){
                releaseReservationClaim(candidate,event,simNow);continue;
            }
            if(driverResources!=null) {
                Assignment task=assignmentRepository.findById(event.getAssignmentId()).orElseThrow();
                var driver=driverResources.reserveReplacement(candidate,task,event.getId(),simNow);
                if(driver.isEmpty()) { releaseReservationClaim(candidate,event,simNow); continue; }
                event.setReplacementDriverId(driver.get().getId());
            }
            LocalDateTime ready=simNow.plusMinutes(event.getReplacementWaitMinutes());
            event.setReplacementVehicleId(candidate.getId());event.setReplacementLicensePlate(candidate.getLicensePlate());
            event.setReplacementSelectedTime(simNow);event.setReplacementReadyTime(ready);event.setPlannedEndTime(ready);
            event.setBreakdownPhase(TransportRandomEvent.BreakdownPhase.REPLACEMENT_PREPARING);
            VehicleReplacementAttempt attempt=new VehicleReplacementAttempt();attempt.setRunId(event.getRunId());
            attempt.setEventId(event.getId());attempt.setAssignmentId(event.getAssignmentId());attempt.setOriginalVehicleId(event.getVehicleId());
            attempt.setOriginalLicensePlate(event.getLicensePlate());attempt.setReplacementVehicleId(candidate.getId());
            attempt.setReplacementLicensePlate(candidate.getLicensePlate());attempt.setSelectedTime(simNow);attempt.setReadyTime(ready);
            attempt.setOriginalDriverId(event.getOriginalDriverId());attempt.setReplacementDriverId(event.getReplacementDriverId());
            attempt.setWaitMinutes(event.getReplacementWaitMinutes());attempt.setRequiredLoad(event.getRequiredLoad());
            attempt.setRequiredVolume(event.getRequiredVolume());attempt.setStatus(VehicleReplacementAttempt.AttemptStatus.RESERVED);
            attempt.setRuleVersion(BreakdownDecisionPolicy.VERSION_V3);replacementAttemptRepository.save(attempt);eventRepository.save(event);return;
        }
        event.setBreakdownPhase(TransportRandomEvent.BreakdownPhase.WAITING_REPLACEMENT);event.setPlannedEndTime(null);
        event.setDelaySeconds(elapsedSeconds(event.getStartTime(),simNow));eventRepository.save(event);
    }

    private boolean eligibleCandidate(Vehicle v,TransportRandomEvent event){
        return v!=null&&!Objects.equals(v.getId(),event.getVehicleId())&&v.getCurrentStatus()==Vehicle.VehicleStatus.IDLE
                &&(planExecution==null||!planExecution.active()||planExecution.canReplace(event.getAssignmentId(),v,event.getRequiredLoad(),event.getRequiredVolume()))
                &&v.getMaxLoadCapacity()!=null&&v.getCargoVolume()!=null&&v.getMaxLoadCapacity()>=event.getRequiredLoad()
                &&v.getCargoVolume()>=event.getRequiredVolume()
                &&assignmentRepository.findActiveAssignmentByVehicle(v.getId()).isEmpty()
                &&eventRepository.findFirstByVehicleIdAndStatus(v.getId(),TransportRandomEvent.EventStatus.ACTIVE).isEmpty()
                &&eventRepository.findByStatus(TransportRandomEvent.EventStatus.ACTIVE).stream()
                    .noneMatch(e->Objects.equals(e.getReplacementVehicleId(),v.getId()));
    }

    private boolean eligibleReservedCandidate(Vehicle v,TransportRandomEvent event){
        return v!=null&&v.getCurrentStatus()==Vehicle.VehicleStatus.RESERVED_REPLACEMENT
                &&(planExecution==null||!planExecution.active()||planExecution.canReplace(event.getAssignmentId(),v,event.getRequiredLoad(),event.getRequiredVolume()))
                &&Objects.equals(v.getReplacementReservationEventId(),event.getId())
                &&v.getMaxLoadCapacity()!=null&&v.getCargoVolume()!=null&&v.getMaxLoadCapacity()>=event.getRequiredLoad()
                &&v.getCargoVolume()>=event.getRequiredVolume()
                &&assignmentRepository.findActiveAssignmentByVehicleForUpdate(v.getId()).isEmpty()
                &&eventRepository.findFirstByVehicleIdAndStatus(v.getId(),TransportRandomEvent.EventStatus.ACTIVE).isEmpty()
                &&eventRepository.findByStatus(TransportRandomEvent.EventStatus.ACTIVE).stream()
                    .noneMatch(e->!Objects.equals(e.getId(),event.getId())&&Objects.equals(e.getReplacementVehicleId(),v.getId()));
    }

    private void cancelAttempt(TransportRandomEvent event,Vehicle candidate,String outcome,LocalDateTime time){
        if(driverResources!=null)driverResources.cancelReservation(event.getReplacementDriverId(),event.getId(),time);
        releaseReservationClaim(candidate,event,time);
        replacementAttemptRepository.findFirstByEventIdAndStatusOrderByIdDesc(event.getId(),VehicleReplacementAttempt.AttemptStatus.RESERVED)
                .ifPresent(a->{a.setStatus(VehicleReplacementAttempt.AttemptStatus.CANCELLED);a.setOutcome(outcome);replacementAttemptRepository.save(a);});
    }
    private void releaseReservationClaim(Vehicle candidate,TransportRandomEvent event,LocalDateTime time){
        if(candidate!=null&&candidate.getId()!=null&&event.getId()!=null
                &&vehicleRepository.releaseReplacementIfOwned(candidate.getId(),event.getId(),time)==1)
            entityManager.refresh(candidate,LockModeType.PESSIMISTIC_WRITE);
    }
    private void clearReservation(TransportRandomEvent event){event.setReplacementVehicleId(null);event.setReplacementLicensePlate(null);
        event.setReplacementDriverId(null);
        event.setReplacementSelectedTime(null);event.setReplacementReadyTime(null);event.setPlannedEndTime(null);
        event.setBreakdownPhase(TransportRandomEvent.BreakdownPhase.WAITING_REPLACEMENT);}
    private void resolveReplacementFailure(TransportRandomEvent event,String outcome,LocalDateTime simNow){
        event.setStatus(TransportRandomEvent.EventStatus.RESOLVED);event.setResolvedTime(simNow);event.setReplacementProcessedTime(simNow);
        event.setReplacementOutcome(outcome);event.setDelaySeconds(elapsedSeconds(event.getStartTime(),simNow));eventRepository.save(event);
    }
    private String recoveryGuardFailure(TransportRandomEvent event,Vehicle vehicle){
        if(event.getOriginalAssignmentStatus()==null&&event.getOriginalLegIndex()==null)return null;
        if(vehicle.getCurrentStatus()!=Vehicle.VehicleStatus.BREAKDOWN)return "VEHICLE_STATUS_CHANGED";
        Assignment original = assignmentRepository.findById(event.getAssignmentId()).orElse(null);
        if (original == null) return "ASSIGNMENT_CHANGED";
        if (original.getAssignedVehicle() == null
                || !java.util.Objects.equals(original.getAssignedVehicle().getId(), event.getVehicleId())) {
            return "ASSIGNMENT_CHANGED";
        }
        if(original.getStatus()!=event.getOriginalAssignmentStatus())return "ASSIGNMENT_STATUS_CHANGED";
        Assignment current=assignmentRepository.findActiveAssignmentByVehicle(event.getVehicleId()).orElse(null);
        if(current==null||!java.util.Objects.equals(current.getId(),event.getAssignmentId()))return "ASSIGNMENT_CHANGED";
        Integer currentLeg = authoritativeMode()?current.getCurrentLegIndex()
                :event.getOriginalDrivingPhaseKey() != null && drivingProgressService != null
                ? drivingProgressService.legIndex(current) : current.getCurrentActionIndex();
        if(!java.util.Objects.equals(currentLeg,event.getOriginalLegIndex()))return "ASSIGNMENT_STAGE_CHANGED";
        if(!authoritativeMode()&&event.getOriginalDrivingPhaseKey()!=null && drivingProgressService!=null){
            var latest=drivingProgressService.latest(event.getVehicleId());
            if(latest==null||!java.util.Objects.equals(latest.getPhaseKey(),event.getOriginalDrivingPhaseKey()))return "DRIVING_PHASE_CHANGED";
        }
        return null;
    }

    public static class TransitionBlockedException extends IllegalStateException {
        public TransitionBlockedException(Long vehicleId) {
            super("vehicle transition is blocked by an active random event: " + vehicleId);
        }
    }
}
