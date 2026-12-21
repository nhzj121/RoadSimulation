package org.example.roadsimulation.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.example.roadsimulation.core.SimulationContext;
import org.example.roadsimulation.evaluation.NodeServiceEpisode;
import org.example.roadsimulation.evaluation.NodeServiceObservationPublisher;
import org.example.roadsimulation.entity.Assignment;
import org.example.roadsimulation.entity.AssignmentDriverHistory;
import org.example.roadsimulation.entity.AssignmentLeg;
import org.example.roadsimulation.entity.AssignmentNode;
import org.example.roadsimulation.entity.Driver;
import org.example.roadsimulation.entity.POI;
import org.example.roadsimulation.entity.Shipment;
import org.example.roadsimulation.entity.ShipmentItem;
import org.example.roadsimulation.entity.Vehicle;
import org.example.roadsimulation.event.ShipmentDeliveredEvent;
import org.example.roadsimulation.repository.AssignmentDriverHistoryRepository;
import org.example.roadsimulation.repository.AssignmentRepository;
import org.example.roadsimulation.repository.DriverRepository;
import org.example.roadsimulation.repository.ShipmentItemRepository;
import org.example.roadsimulation.repository.ShipmentRepository;
import org.example.roadsimulation.repository.VehicleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
public class TransportLifecycleService {
    @Autowired private DriverConditionService driverConditions;
    private DriverResourceService driverResources;

    @Autowired
    public void setDriverResources(DriverResourceService driverResources) {
        this.driverResources = Objects.requireNonNull(driverResources);
    }
    @org.springframework.beans.factory.annotation.Autowired
    private DrivingProgressService drivingProgressService;

    private static final Logger log = LoggerFactory.getLogger(TransportLifecycleService.class);

    // Phase 1：兼容前端的状态窗口也引用唯一后端 tick；它仍不改变当前前端完成权，留待 Phase 4。
    private static final Duration FRONTEND_ORDER_DRIVING_WINDOW = SimulationContext.TICK_DURATION;
    // Phase 4：路段完成后的装卸/途经动作至少占用一个完整仿真 tick。
    private static final Duration BACKEND_NODE_ACTION_WINDOW = SimulationContext.TICK_DURATION;

    private final ShipmentRepository shipmentRepository;
    private final ShipmentItemRepository shipmentItemRepository;
    private final AssignmentRepository assignmentRepository;
    private final VehicleRepository vehicleRepository;
    private final DriverRepository driverRepository;
    private final DriverPreferenceScorer driverPreferenceScorer;
    private final AssignmentDriverHistoryRepository driverHistoryRepository;
    // Phase 1：生产环境中缺省业务时间必须回到唯一的 SimulationContext，而不是系统墙上时间。
    private final SimulationContext simulationContext;
    private final ApplicationEventPublisher eventPublisher;
    // Phase 7B：观察器只复制已完成的生命周期事实，绝不参与状态选择或路段推进。
    private final NodeServiceObservationPublisher nodeServiceObservationPublisher;
    @Autowired
    private TransportRandomEventService transportRandomEventService;

    @PersistenceContext
    private EntityManager entityManager;

    /**
     * Phase 1：保留四参数构造器供现有纯单元测试使用；测试应优先显式传入 simNow。
     */
    public TransportLifecycleService(
            ShipmentRepository shipmentRepository,
            ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,
            VehicleRepository vehicleRepository,
            TransportRandomEventService transportRandomEventService
    ) {
        this(
                shipmentRepository,
                shipmentItemRepository,
                assignmentRepository,
                vehicleRepository,
                null,
                null,
                null,
                null,
                null,
                null
        );
        this.transportRandomEventService=transportRandomEventService;
    }

    public TransportLifecycleService(ShipmentRepository shipmentRepository,ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,VehicleRepository vehicleRepository){
        this(shipmentRepository,shipmentItemRepository,assignmentRepository,vehicleRepository,
                (TransportRandomEventService)null);
    }

    /**
     * Phase 1：保留五参数构造器供既有纯单元测试使用；测试未显式注入观察器时不发布事件。
     */
    public TransportLifecycleService(
            ShipmentRepository shipmentRepository,
            ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,
            VehicleRepository vehicleRepository,
            SimulationContext simulationContext
    ) {
        this(
                shipmentRepository,
                shipmentItemRepository,
                assignmentRepository,
                vehicleRepository,
                simulationContext,
                null,
                null,
                null,
                null,
                null
        );
    }

    /**
     * Phase 7B：保留节点观察器测试构造器；生产事件发布器在纯单元测试中保持为空。
     */
    public TransportLifecycleService(
            ShipmentRepository shipmentRepository,
            ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,
            VehicleRepository vehicleRepository,
            SimulationContext simulationContext,
            NodeServiceObservationPublisher nodeServiceObservationPublisher
    ) {
        this(
                shipmentRepository,
                shipmentItemRepository,
                assignmentRepository,
                vehicleRepository,
                simulationContext,
                null,
                nodeServiceObservationPublisher,
                null,
                null,
                null
        );
    }

    /**
     * 司机接入运输链：测试或兼容调用可只注入 DriverRepository。
     */
    public TransportLifecycleService(
            ShipmentRepository shipmentRepository,
            ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,
            VehicleRepository vehicleRepository,
            SimulationContext simulationContext,
            DriverRepository driverRepository
    ) {
        this(shipmentRepository, shipmentItemRepository, assignmentRepository, vehicleRepository,
                simulationContext, null, null, driverRepository, null, null);
    }

    /**
     * 司机偏好：生产构造器注入 DriverPreferenceScorer，绑定司机时按偏好选择。
     */
    public TransportLifecycleService(
            ShipmentRepository shipmentRepository,
            ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,
            VehicleRepository vehicleRepository,
            SimulationContext simulationContext,
            DriverRepository driverRepository,
            DriverPreferenceScorer driverPreferenceScorer
    ) {
        this(shipmentRepository, shipmentItemRepository, assignmentRepository, vehicleRepository,
                simulationContext, null, null, driverRepository, driverPreferenceScorer, null);
    }

    /**
     * 保留 driver 分支的八参数构造方式，供现有纯单元测试使用。
     */
    public TransportLifecycleService(
            ShipmentRepository shipmentRepository,
            ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,
            VehicleRepository vehicleRepository,
            SimulationContext simulationContext,
            DriverRepository driverRepository,
            DriverPreferenceScorer driverPreferenceScorer,
            AssignmentDriverHistoryRepository driverHistoryRepository
    ) {
        this(shipmentRepository, shipmentItemRepository, assignmentRepository, vehicleRepository,
                simulationContext, null, null, driverRepository, driverPreferenceScorer, driverHistoryRepository);
    }

    /**
     * 保留 master 的事件与评价观察器构造方式，供现有纯单元测试使用。
     */
    public TransportLifecycleService(
            ShipmentRepository shipmentRepository,
            ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,
            VehicleRepository vehicleRepository,
            SimulationContext simulationContext,
            ApplicationEventPublisher eventPublisher,
            NodeServiceObservationPublisher nodeServiceObservationPublisher
    ) {
        this(shipmentRepository, shipmentItemRepository, assignmentRepository, vehicleRepository,
                simulationContext, eventPublisher, nodeServiceObservationPublisher, null, null, null);
    }

    /**
     * Spring 生产环境只使用这一条无歧义构造路径，合并注入 master 生命周期依赖和司机依赖。
     */
    @Autowired
    public TransportLifecycleService(
            ShipmentRepository shipmentRepository,
            ShipmentItemRepository shipmentItemRepository,
            AssignmentRepository assignmentRepository,
            VehicleRepository vehicleRepository,
            SimulationContext simulationContext,
            ApplicationEventPublisher eventPublisher,
            NodeServiceObservationPublisher nodeServiceObservationPublisher,
            DriverRepository driverRepository,
            DriverPreferenceScorer driverPreferenceScorer,
            AssignmentDriverHistoryRepository driverHistoryRepository
    ) {
        this.shipmentRepository = shipmentRepository;
        this.shipmentItemRepository = shipmentItemRepository;
        this.assignmentRepository = assignmentRepository;
        this.vehicleRepository = vehicleRepository;
        this.simulationContext = simulationContext;
        this.eventPublisher = eventPublisher;
        this.nodeServiceObservationPublisher = nodeServiceObservationPublisher;
        this.driverRepository = driverRepository;
        this.driverPreferenceScorer = driverPreferenceScorer;
        this.driverHistoryRepository = driverHistoryRepository;
    }

    public record LoadingCompletionResult(
            Long assignmentId,
            Long vehicleId,
            Double currentLoad,
            Double currentVolume
    ) {
    }

    @Transactional
    public Assignment startAssignmentExecution(
            Assignment assignment,
            Vehicle vehicle,
            LocalDateTime simNow,
            String actor
    ) {
        if (assignment == null) {
            return null;
        }
        LocalDateTime now = resolveTime(simNow);
        Vehicle managedVehicle = resolveVehicle(vehicle, assignment);
        bindDriverRequired(assignment, managedVehicle, actor);

        assignment.setStatus(Assignment.AssignmentStatus.IN_PROGRESS);
        if (assignment.getStartTime() == null) {
            assignment.setStartTime(now);
        }
        if (assignment.getCurrentActionIndex() == null) {
            assignment.setCurrentActionIndex(0);
        }
        assignment.setUpdatedBy(actor);
        assignment.setUpdatedTime(LocalDateTime.now());

        Set<Shipment> touchedShipments = new LinkedHashSet<>();
        for (ShipmentItem item : getAssignmentItems(assignment)) {
            if (item == null || isTerminalItem(item)) {
                continue;
            }
            item.setAssignment(assignment);
            item.setStatus(ShipmentItem.ShipmentItemStatus.ASSIGNED);
            item.setUpdatedBy(actor);
            item.setUpdatedTime(LocalDateTime.now());
            shipmentItemRepository.save(item);
            if (item.getShipment() != null) {
                touchedShipments.add(item.getShipment());
            }
        }

        if (managedVehicle != null) {
            managedVehicle.addAssignment(assignment);
            managedVehicle.transitionToStatus(
                    Vehicle.VehicleStatus.ORDER_DRIVING,
                    now,
                    FRONTEND_ORDER_DRIVING_WINDOW
            );
            // Phase 1：运输生命周期中的车辆载重统一通过吨制入口写入。
            managedVehicle.setCurrentLoadTonnes(0.0);
            managedVehicle.setCurrentVolumn(0.0);
            managedVehicle.setUpdatedBy(actor);
            managedVehicle.setUpdatedTime(LocalDateTime.now());
            vehicleRepository.save(managedVehicle);
        }

        Assignment saved = assignmentRepository.save(assignment);
        if (driverConditions != null) driverConditions.recordOwner(saved, managedVehicle, assignment.getAssignedDriver());
        refreshShipments(touchedShipments);
        return saved;
    }

    @Transactional
    public void markLoadingCompleted(Assignment assignment, LocalDateTime simNow, String actor) {
        if (!isActiveAssignment(assignment)) {
            return;
        }
        Set<Shipment> touchedShipments = new LinkedHashSet<>();
        for (ShipmentItem item : getAssignmentItems(assignment)) {
            if (item == null || isTerminalItem(item)) {
                continue;
            }
            if (item.getStatus() == ShipmentItem.ShipmentItemStatus.ASSIGNED) {
                item.setStatus(ShipmentItem.ShipmentItemStatus.LOADED);
                item.setUpdatedBy(actor);
                item.setUpdatedTime(LocalDateTime.now());
                shipmentItemRepository.save(item);
            }
            if (item.getShipment() != null) {
                touchedShipments.add(item.getShipment());
            }
        }
        refreshShipments(touchedShipments);
        syncVehicleRuntimeLoad(assignment, null, actor);
        if (!hasNodes(assignment) && nodeServiceObservationPublisher != null) {
            // Phase 7B：普通任务没有 AssignmentNode，装货窗口到期即形成唯一 LOAD 完成事件。
            nodeServiceObservationPublisher.serviceCompleted(
                    assignment,
                    assignment.getAssignedVehicle(),
                    null,
                    NodeServiceEpisode.ActionType.LOAD,
                    resolveTime(simNow)
            );
        }
    }

    @Transactional
    public LoadingCompletionResult markFrontendLoadingCompleted(
            Long assignmentId,
            Long vehicleId,
            LocalDateTime simNow,
            String actor
    ) {
        if (assignmentId == null) {
            throw new IllegalArgumentException("assignmentId is required");
        }
        if (vehicleId == null) {
            throw new IllegalArgumentException("vehicleId is required");
        }

        Assignment assignment = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Assignment not found: " + assignmentId));
        if (isClosedAssignment(assignment)) {
            throw new IllegalStateException("Assignment is closed: " + assignmentId);
        }
        if (hasNodes(assignment)) {
            throw new IllegalArgumentException("VRP assignments are not supported by assignment-loaded");
        }

        Vehicle assignedVehicle = assignment.getAssignedVehicle();
        if (assignedVehicle == null || assignedVehicle.getId() == null) {
            throw new IllegalStateException("No vehicle assigned to assignment: " + assignmentId);
        }
        if (!vehicleId.equals(assignedVehicle.getId())) {
            throw new IllegalArgumentException("Vehicle does not match assignment: " + vehicleId);
        }
        Vehicle managedVehicle = vehicleRepository.findByIdForUpdate(vehicleId)
                .orElseThrow(() -> new IllegalArgumentException("Vehicle not found: " + vehicleId));

        LocalDateTime now = resolveTime(simNow);
        if (transportRandomEventService != null && transportRandomEventService.isTransitionBlocked(vehicleId, now)) {
            throw new TransportRandomEventService.TransitionBlockedException(vehicleId);
        }
        if (drivingProgressService != null && drivingProgressService.enabled()
                && (managedVehicle.getCurrentStatus() != Vehicle.VehicleStatus.TRANSPORT_DRIVING)
                && (managedVehicle.getCurrentStatus() != Vehicle.VehicleStatus.LOADING
                    || managedVehicle.getStatusEndTime() == null || now.isBefore(managedVehicle.getStatusEndTime()))) {
            throw new TransportRandomEventService.TransitionBlockedException(vehicleId);
        }
        String effectiveActor = actor != null ? actor : "Frontend loading completion";

        if (assignment.getStatus() == Assignment.AssignmentStatus.ASSIGNED) {
            assignment = startAssignmentExecution(assignment, managedVehicle, now, effectiveActor);
            managedVehicle = resolveVehicle(managedVehicle, assignment);
        }
        if (!isActiveAssignment(assignment)) {
            throw new IllegalStateException("Assignment is not active: " + assignment.getStatus());
        }

        Set<ShipmentItem> items = getAssignmentItems(assignment);
        if (items.isEmpty()) {
            throw new IllegalStateException("Assignment has no shipment items: " + assignmentId);
        }

        boolean shouldCompleteLoading = hasAssignedItems(items);
        if (shouldCompleteLoading) {
            markLoadingCompleted(assignment, now, effectiveActor);
            assignment.moveToNextAction(now);
            assignment.setUpdatedBy(effectiveActor);
            assignment.setUpdatedTime(LocalDateTime.now());
            assignmentRepository.save(assignment);
        } else {
            syncVehicleRuntimeLoad(assignment, managedVehicle, effectiveActor);
        }

        managedVehicle = resolveVehicle(managedVehicle, assignment);
        if (managedVehicle != null && shouldMarkTransportDriving(managedVehicle)) {
            managedVehicle.transitionToStatus(Vehicle.VehicleStatus.TRANSPORT_DRIVING, now, Duration.ofMinutes(30));
            managedVehicle.setUpdatedBy(effectiveActor);
            managedVehicle.setUpdatedTime(LocalDateTime.now());
            vehicleRepository.save(managedVehicle);
        }

        return new LoadingCompletionResult(
                assignment.getId(),
                managedVehicle != null ? managedVehicle.getId() : vehicleId,
                // Phase 1：前端兼容响应数值仍不变，但来源明确为吨制运行时载重。
                managedVehicle != null ? safe(managedVehicle.getCurrentLoadTonnes()) : 0.0,
                managedVehicle != null ? safe(managedVehicle.getCurrentVolumn()) : 0.0
        );
    }

    @Transactional
    public void markTransportStarted(Assignment assignment, LocalDateTime simNow, String actor) {
        if (!isActiveAssignment(assignment)) {
            return;
        }
        Set<Shipment> touchedShipments = new LinkedHashSet<>();
        for (ShipmentItem item : getAssignmentItems(assignment)) {
            if (item == null || isTerminalItem(item)) {
                continue;
            }
            // Phase 4 修复：VRP 后续提货点的 ASSIGNED 货物尚未上车，不能因另一票货物出发而提前进入运输中。
            // 普通任务保留旧 ASSIGNED 兼容入口；节点任务只有已完成装货的 LOADED 项可以转为 IN_TRANSIT。
            if (item.getStatus() == ShipmentItem.ShipmentItemStatus.LOADED
                    || (!hasNodes(assignment) && item.getStatus() == ShipmentItem.ShipmentItemStatus.ASSIGNED)) {
                item.setStatus(ShipmentItem.ShipmentItemStatus.IN_TRANSIT);
                item.setUpdatedBy(actor);
                item.setUpdatedTime(LocalDateTime.now());
                shipmentItemRepository.save(item);
            }
            if (item.getShipment() != null) {
                touchedShipments.add(item.getShipment());
            }
        }
        refreshShipments(touchedShipments);
        syncVehicleRuntimeLoad(assignment, null, actor);
    }

    @Transactional
    public void markCurrentNodeCompleted(
            Assignment assignment,
            Vehicle vehicle,
            LocalDateTime simNow,
            String actor
    ) {
        if (!isActiveAssignment(assignment) || !hasNodes(assignment)) {
            return;
        }

        LocalDateTime now = resolveTime(simNow);
        AssignmentNode node = resolveCurrentNode(assignment);
        if (node == null || node.isCompleted()) {
            return;
        }

        Set<Shipment> touchedShipments = new LinkedHashSet<>();
        ShipmentItem item = node.getShipmentItem();
        if (item != null && item.getStatus() != ShipmentItem.ShipmentItemStatus.CANCELLED) {
            if (node.getActionType() == AssignmentNode.NodeActionType.LOAD) {
                item.setAssignment(assignment);
                item.setStatus(ShipmentItem.ShipmentItemStatus.LOADED);
            } else if (node.getActionType() == AssignmentNode.NodeActionType.UNLOAD) {
                item.setStatus(ShipmentItem.ShipmentItemStatus.DELIVERED);
            }
            item.setUpdatedBy(actor);
            item.setUpdatedTime(LocalDateTime.now());
            shipmentItemRepository.save(item);
            if (item.getShipment() != null) {
                touchedShipments.add(item.getShipment());
            }
        }

        node.setCompleted(true);
        // Phase 7B：旧字段固定回归“到达时间”语义；历史任务缺少开始观察时才以完成时刻兜底。
        if (node.getActualArrivalTime() == null) {
            node.setActualArrivalTime(now);
        }
        advanceNodeIndex(assignment);
        assignment.setUpdatedBy(actor);
        assignment.setUpdatedTime(LocalDateTime.now());
        assignmentRepository.save(assignment);

        syncVehicleRuntimeLoad(assignment, vehicle, actor);
        refreshShipments(touchedShipments);
        NodeServiceEpisode.ActionType completedAction = nodeServiceAction(node.getActionType());
        if (completedAction != null && nodeServiceObservationPublisher != null) {
            // Phase 7B：VRP 每个 LOAD/UNLOAD 节点各自闭合，不把 PASS_BY 驻留计入装卸服务。
            nodeServiceObservationPublisher.serviceCompleted(
                    assignment, vehicle, node, completedAction, now
            );
        }
    }

    @Transactional
    public void syncVehicleRuntimeLoad(Assignment assignment, Vehicle vehicle, String actor) {
        if (assignment == null) {
            return;
        }
        Vehicle managedVehicle = resolveVehicle(vehicle, assignment);
        if (managedVehicle == null) {
            return;
        }

        double[] loadAndVolume = hasNodes(assignment)
                ? calculateCompletedNodeLoad(assignment)
                : calculateLoadedItemLoad(assignment);

        // Phase 1：loadAndVolume[0] 的运输语义固定为吨，写入明确的吨制入口。
        managedVehicle.setCurrentLoadTonnes(loadAndVolume[0]);
        managedVehicle.setCurrentVolumn(loadAndVolume[1]);
        managedVehicle.setUpdatedBy(actor);
        managedVehicle.setUpdatedTime(LocalDateTime.now());
        vehicleRepository.save(managedVehicle);
    }

    public boolean hasPendingNodes(Assignment assignment) {
        return resolveCurrentNode(assignment) != null;
    }

    /**
     * 司机接入运输链：任务启动前必须绑定司机。
     * 优先沿用任务预设的司机；否则从车辆 driver_vehicle 关联司机中选空闲（IDLE）者。
     * 生产环境找不到空闲司机时拒绝任务启动，依赖外层事务回滚任务和车辆状态。
     */
    private void bindDriverRequired(Assignment assignment, Vehicle vehicle, String actor) {
        if (driverResources != null) {
            driverResources.claimForAssignment(assignment, vehicle, resolveTime(null), actor);
            return;
        }
        if (driverRepository == null) {
            // 仅保留给不加载司机模块的旧纯单元测试构造路径；Spring生产构造器始终注入仓库。
            return;
        }
        if (assignment == null || vehicle == null || vehicle.getId() == null) {
            throw new IllegalStateException("任务启动必须具有有效车辆和司机池");
        }
        Driver driver;
        if (assignment.getAssignedDriver() != null && assignment.getAssignedDriver().getId() != null) {
            driver = driverRepository.findById(assignment.getAssignedDriver().getId()).orElse(null);
            boolean alreadyOwnsAssignment = driver != null && driver.getAssignments() != null
                    && driver.getAssignments().stream().anyMatch(existing -> existing != null
                    && Objects.equals(existing.getId(), assignment.getId()));
            boolean belongsToVehicle = driver != null && vehicle.getDrivers() != null
                    && vehicle.getDrivers().stream().anyMatch(candidate -> candidate != null
                    && Objects.equals(candidate.getId(), driver.getId()));
            boolean available = driver != null && (driver.getCurrentStatus() == Driver.DriverStatus.IDLE
                    || (driver.getCurrentStatus() == Driver.DriverStatus.ASSIGNED && alreadyOwnsAssignment));
            if (!belongsToVehicle || !available) {
                throw new IllegalStateException("任务 " + assignment.getId() + " 的预设司机不可用");
            }
        } else {
            driver = selectIdleDriver(assignment, vehicle, null);
            if (driver == null) {
                throw new IllegalStateException("车辆 " + vehicle.getId() + " 没有空闲司机，任务禁止启动");
            }
        }
        Driver.DriverStatus beforeStatus = driver.getCurrentStatus();
        driver.setCurrentStatus(Driver.DriverStatus.ASSIGNED);
        driver.setUpdatedBy(actor);
        driver.setUpdatedTime(LocalDateTime.now());
        driver.addAssignment(assignment);
        driverRepository.save(driver);
        recordDriverHistory(assignment, driver, AssignmentDriverHistory.Action.BIND,
                "任务启动绑定", actor, beforeStatus, Driver.DriverStatus.ASSIGNED);
    }

    /**
     * 从任务车辆的空闲司机中选最优（多名时按对首个运单项的偏好得分），
     * exclude 用于换司机时排除原司机；无候选返回 null。
     */
    private Driver selectIdleDriver(Assignment assignment, Vehicle vehicle, Driver exclude) {
        return selectIdleDriver(assignment, vehicle, exclude, Set.of());
    }

    private Driver selectIdleDriver(
            Assignment assignment,
            Vehicle vehicle,
            Driver exclude,
            Set<Driver> reserved
    ) {
        if (vehicle == null || vehicle.getDrivers() == null || vehicle.getDrivers().isEmpty()) {
            return null;
        }
        List<Driver> idleDrivers = vehicle.getDrivers().stream()
                .filter(d -> d != null && d.getCurrentStatus() == Driver.DriverStatus.IDLE)
                .filter(d -> exclude == null || d.getId() == null || !d.getId().equals(exclude.getId()))
                .filter(d -> !reserved.contains(d))
                .toList();
        if (idleDrivers.isEmpty()) {
            return null;
        }
        // 司机偏好只决定候选顺序；同分时按稳定业务键 driverId 升序。
        ShipmentItem scoringItem = getAssignmentItems(assignment).stream().findFirst().orElse(null);
        return idleDrivers.stream()
                .sorted(Comparator
                        .comparingDouble((Driver candidate) -> driverPreferenceScorer == null
                                ? 0.0 : driverPreferenceScorer.scoreFor(candidate, scoringItem))
                        .reversed()
                        .thenComparing(Driver::getId, Comparator.nullsLast(Long::compareTo)))
                .findFirst()
                .orElse(idleDrivers.get(0));
    }

    /**
     * 原子修改司机状态。任务中司机离开 ASSIGNED 前必须为其全部进行中任务找到替补；
     * 任一任务没有替补时抛出异常并回滚整次状态修改。
     */
    @Transactional
    public Driver updateDriverStatusRequired(Long driverId, Driver.DriverStatus status, String reason) {
        if (driverRepository == null || driverId == null || status == null) {
            throw new IllegalArgumentException("司机和目标状态不能为空");
        }
        Driver driver = (driverResources == null ? driverRepository.findById(driverId) : driverRepository.findByIdForUpdate(driverId))
                .orElseThrow(() -> new IllegalArgumentException("司机不存在，ID: " + driverId));
        if (driver.getReservedReplacementEventId() != null)
            throw new IllegalStateException("司机已被换车事件预留，不能单独改变状态");
        if (driver.getCurrentStatus() != Driver.DriverStatus.ASSIGNED
                || status == Driver.DriverStatus.ASSIGNED) {
            driver.setCurrentStatus(status);
            driver.setUpdatedBy(reason);
            driver.setUpdatedTime(LocalDateTime.now());
            return driverRepository.save(driver);
        }

        List<Assignment> openAssignments = driver.getAssignments().stream()
                .filter(a -> a != null && !a.isCompleted() && !a.isCancelled()
                        && a.getStatus() != Assignment.AssignmentStatus.FAILED)
                .toList();
        List<DriverReplacement> replacements = requireReplacements(driver, openAssignments);
        driver.setCurrentStatus(status);
        driver.setUpdatedBy(reason);
        driver.setUpdatedTime(LocalDateTime.now());
        driverRepository.save(driver);
        for (DriverReplacement replacement : replacements) {
            replaceDriverForAssignment(
                    driver, replacement.assignment(), replacement.replacement(), reason);
        }
        return driver;
    }

    /**
     * 司机接入运输链：任务进入终态（完成/取消/失败）后释放司机。
     * 保留 assignedDriver 历史归属；仅当司机没有其他进行中任务时恢复空闲。
     */
    private void releaseDriverIfIdle(Assignment assignment, String actor) {
        if (driverRepository == null || assignment == null
                || assignment.getAssignedDriver() == null
                || assignment.getAssignedDriver().getId() == null) {
            return;
        }
        Driver driver = (driverResources == null ? driverRepository.findById(assignment.getAssignedDriver().getId())
                : driverRepository.findByIdForUpdate(assignment.getAssignedDriver().getId())).orElse(null);
        // 仅任务中司机可释放；防止覆盖行为状态表新状态（REJECTING/MAINTENANCE）
        if (driver == null
                || driver.getCurrentStatus() != Driver.DriverStatus.ASSIGNED
                || driver.getReservedReplacementEventId() != null
                || driver.getCurrentAssignment() != null) {
            return;
        }
        driver.setCurrentStatus(Driver.DriverStatus.IDLE);
        driver.setUpdatedBy(actor);
        driver.setUpdatedTime(LocalDateTime.now());
        driverRepository.save(driver);
        recordDriverHistory(assignment, driver, AssignmentDriverHistory.Action.RELEASE,
                actor, actor, Driver.DriverStatus.ASSIGNED, Driver.DriverStatus.IDLE);
    }

    /**
     * 手动 PATCH 触发换司机：司机状态离开 ASSIGNED 且仍持有未完成任务时，
     * 从任务车辆的空闲司机池选替补接手；无替补时抛出异常，禁止产生无司机任务。
     * 返回是否有任务完成了换绑。
     */
    @Transactional
    public boolean reassignDriverIfNeeded(Long driverId, String reason) {
        if (driverRepository == null || driverId == null) {
            return false;
        }
        Driver oldDriver = driverRepository.findById(driverId).orElse(null);
        if (oldDriver == null || oldDriver.getCurrentStatus() == Driver.DriverStatus.ASSIGNED) {
            return false;
        }
        List<Assignment> openAssignments = oldDriver.getAssignments().stream()
                .filter(a -> a != null && !a.isCompleted() && !a.isCancelled()
                        && a.getStatus() != Assignment.AssignmentStatus.FAILED)
                .toList();
        if (openAssignments.isEmpty()) {
            return false;
        }
        List<DriverReplacement> replacements = requireReplacements(oldDriver, openAssignments);
        boolean replaced = false;
        for (DriverReplacement replacement : replacements) {
            if (replaceDriverForAssignment(
                    oldDriver, replacement.assignment(), replacement.replacement(), reason)) {
                replaced = true;
            }
        }
        return replaced;
    }

    /**
     * 单个任务的换司机：解绑老司机（保留其新状态，由状态表或人工恢复），
     * 记录 RELEASE 历史行；有替补则绑定并置 ASSIGNED，记录 BIND 历史行。
     */
    private boolean replaceDriverForAssignment(
            Driver oldDriver,
            Assignment assignment,
            Driver replacement,
            String reason
    ) {
        Driver.DriverStatus oldDriverNewStatus = oldDriver.getCurrentStatus();

        if (replacement == null) {
            throw new IllegalStateException("任务 " + assignment.getId() + " 没有可用替补司机");
        }

        if (driverResources != null) {
            // Claim against the new owner before publishing the release of the old one.
            assignment.setAssignedDriver(replacement);
            driverResources.claimForAssignment(assignment, assignment.getAssignedVehicle(), resolveTime(null), reason);
            oldDriver.removeAssignment(assignment);
            assignment.setAssignedDriver(replacement);
            driverRepository.save(oldDriver);
            recordDriverHistory(assignment, oldDriver, AssignmentDriverHistory.Action.RELEASE,
                    reason, reason, Driver.DriverStatus.ASSIGNED, oldDriverNewStatus);
            assignmentRepository.save(assignment);
            if (driverConditions != null) driverConditions.recordOwner(assignment, assignment.getAssignedVehicle(), replacement);
            return true;
        }

        oldDriver.removeAssignment(assignment);
        driverRepository.save(oldDriver);
        recordDriverHistory(assignment, oldDriver, AssignmentDriverHistory.Action.RELEASE,
                reason, reason, Driver.DriverStatus.ASSIGNED, oldDriverNewStatus);

        Driver.DriverStatus beforeStatus = replacement.getCurrentStatus();
        replacement.setCurrentStatus(Driver.DriverStatus.ASSIGNED);
        replacement.setUpdatedBy(reason);
        replacement.setUpdatedTime(LocalDateTime.now());
        replacement.addAssignment(assignment);
        driverRepository.save(replacement);
        recordDriverHistory(assignment, replacement, AssignmentDriverHistory.Action.BIND,
                reason, reason, beforeStatus, Driver.DriverStatus.ASSIGNED);
        assignmentRepository.save(assignment);
        if (driverConditions != null) driverConditions.recordOwner(assignment, assignment.getAssignedVehicle(), replacement);

        log.info("任务 {} 换司机：司机 {}（{}）→ 司机 {}（{}），原因: {}",
                assignment.getId(), oldDriver.getId(), oldDriverNewStatus,
                replacement.getId(), beforeStatus, reason);
        return true;
    }

    /** 在修改任何实体前，为全部任务预留互不冲突的替补司机。 */
    private List<DriverReplacement> requireReplacements(
            Driver oldDriver,
            List<Assignment> assignments
    ) {
        Set<Driver> reserved = new HashSet<>();
        List<DriverReplacement> result = new ArrayList<>();
        for (Assignment assignment : assignments) {
            Driver replacement = selectIdleDriver(
                    assignment, assignment.getAssignedVehicle(), oldDriver, reserved);
            if (replacement == null) {
                throw new IllegalStateException("任务 " + assignment.getId() + " 没有可用替补司机");
            }
            reserved.add(replacement);
            result.add(new DriverReplacement(assignment, replacement));
        }
        return result;
    }

    private record DriverReplacement(Assignment assignment, Driver replacement) {}

    /**
     * 记录司机-任务交接历史行（append-only），历史仓库未注入时静默跳过。
     */
    private void recordDriverHistory(Assignment assignment, Driver driver,
                                     AssignmentDriverHistory.Action action,
                                     String reason, String actor,
                                     Driver.DriverStatus fromStatus, Driver.DriverStatus toStatus) {
        if (driverHistoryRepository == null || assignment == null || assignment.getId() == null
                || driver == null) {
            return;
        }
        AssignmentDriverHistory history = new AssignmentDriverHistory();
        history.setAssignmentId(assignment.getId());
        history.setDriverId(driver.getId());
        history.setDriverName(driver.getDriverName());
        history.setAction(action);
        history.setReason(reason);
        history.setFromStatus(fromStatus != null ? fromStatus.name() : null);
        history.setToStatus(toStatus != null ? toStatus.name() : null);
        history.setSimTime(simulationContext != null ? simulationContext.getCurrentSimTime() : LocalDateTime.now());
        history.setActor(actor);
        driverHistoryRepository.save(history);
    }

    /**
     * Phase 4：消费唯一的 LegCompleted 事件，把车辆从行驶态转入目标节点动作。
     *
     * <p>这里只处理“到达后做什么”，不再计算路段秒数。最后一段到达也仅进入
     * UNLOADING，Assignment.COMPLETED 必须等后端卸货窗口结束。</p>
     */
    @Transactional
    public void handleLegCompleted(
            Assignment assignment,
            AssignmentLeg leg,
            Vehicle vehicle,
            LocalDateTime nextActionStart,
            boolean allLegsCompleted,
            String actor
    ) {
        if (!isActiveAssignment(assignment) || leg == null
                || leg.getProgressStatus() != AssignmentLeg.ProgressStatus.COMPLETED) {
            return;
        }

        Vehicle managedVehicle = resolveVehicle(vehicle, assignment);
        if (managedVehicle == null) {
            throw new IllegalStateException("Completed leg has no assigned vehicle: assignmentId=" + assignment.getId());
        }

        // Phase 4：到达坐标与路段完成同事务落库，后续前端只需投影后端位置。
        if (leg.getToPOI() != null) {
            POI destination = resolvePoi(leg.getToPOI());
            managedVehicle.setCurrentPOI(destination);
            managedVehicle.setCurrentLongitude(destination.getLongitude());
            managedVehicle.setCurrentLatitude(destination.getLatitude());
        }

        Vehicle.VehicleStatus nextStatus = resolveArrivalActionStatus(leg, allLegsCompleted);
        LocalDateTime actionStart = resolveTime(nextActionStart);
        AssignmentNode arrivalNode = leg.getToNode();
        if (arrivalNode != null && arrivalNode.getActualArrivalTime() == null) {
            // Phase 7B：到达事实必须在路段完成边界记录，不能再等装卸窗口结束后覆盖。
            arrivalNode.setActualArrivalTime(actionStart);
        }
        managedVehicle.transitionToStatus(nextStatus, actionStart, BACKEND_NODE_ACTION_WINDOW);
        managedVehicle.setUpdatedBy(actor);
        managedVehicle.setUpdatedTime(LocalDateTime.now());
        vehicleRepository.save(managedVehicle);
        if (nodeServiceObservationPublisher != null) {
            // Phase 7B：发布发生在既有状态写入之后；账本监听器只会在当前事务提交后落库。
            nodeServiceObservationPublisher.serviceStarted(
                    assignment, leg, managedVehicle, nextStatus, actionStart
            );
        }
    }

    /**
     * Phase 4：VRP 优先使用路段目标节点动作；普通两段任务使用“中间到达=装货，最终到达=卸货”。
     */
    private Vehicle.VehicleStatus resolveArrivalActionStatus(AssignmentLeg leg, boolean allLegsCompleted) {
        AssignmentNode toNode = leg.getToNode();
        if (allLegsCompleted) {
            // Phase 4：最终路段必须落到卸货阶段；VRP 若把最终节点规划成 LOAD/PASS_BY，
            // 说明节点链与路段链已经错位，失败封闭比静默完成错误任务更安全。
            if (toNode != null && toNode.getActionType() != null
                    && toNode.getActionType() != AssignmentNode.NodeActionType.UNLOAD) {
                throw new IllegalStateException(
                        "Final assignment leg must target an UNLOAD node: assignmentId="
                                + (leg.getAssignment() == null ? null : leg.getAssignment().getId())
                                + ", legIndex=" + leg.getSequenceIndex()
                                + ", action=" + toNode.getActionType()
                );
            }
            return Vehicle.VehicleStatus.UNLOADING;
        }
        if (toNode != null && toNode.getActionType() != null) {
            return switch (toNode.getActionType()) {
                case LOAD -> Vehicle.VehicleStatus.LOADING;
                case UNLOAD -> Vehicle.VehicleStatus.UNLOADING;
                case PASS_BY -> Vehicle.VehicleStatus.WAITING;
            };
        }
        // Phase 4：普通任务的非最终路段固定视为到达装货点。
        return Vehicle.VehicleStatus.LOADING;
    }

    @Transactional
    public void completeDelivery(
            Assignment assignment,
            Vehicle vehicle,
            POI endPOI,
            LocalDateTime simNow,
            String actor
    ) {
        if (assignment == null || isClosedAssignment(assignment)) {
            return;
        }
        LocalDateTime now = resolveTime(simNow);
        Set<Shipment> touchedShipments = new LinkedHashSet<>();

        for (ShipmentItem item : getAssignmentItems(assignment)) {
            if (item == null || item.getStatus() == ShipmentItem.ShipmentItemStatus.CANCELLED) {
                continue;
            }
            item.setStatus(ShipmentItem.ShipmentItemStatus.DELIVERED);
            item.setUpdatedBy(actor);
            item.setUpdatedTime(LocalDateTime.now());
            shipmentItemRepository.save(item);
            if (item.getShipment() != null) {
                touchedShipments.add(item.getShipment());
            }
        }

        assignment.setStatus(Assignment.AssignmentStatus.COMPLETED);
        if (driverConditions != null) driverConditions.recordEnd(assignment);
        assignment.setEndTime(now);
        assignment.setUpdatedBy(actor);
        assignment.setUpdatedTime(LocalDateTime.now());
        assignmentRepository.save(assignment);

        releaseDriverIfIdle(assignment, actor);

        Vehicle managedVehicle = resolveVehicle(vehicle, assignment);
        if (managedVehicle != null) {
            releaseVehicleStatus(managedVehicle,now);
            if (endPOI != null) {
                POI destination = resolvePoi(endPOI);
                managedVehicle.setCurrentPOI(destination);
                managedVehicle.setCurrentLongitude(destination.getLongitude());
                managedVehicle.setCurrentLatitude(destination.getLatitude());
            }
            // Phase 1：交付完成释放车辆时，吨制运行载重归零。
            managedVehicle.setCurrentLoadTonnes(0.0);
            managedVehicle.setCurrentVolumn(0.0);
            managedVehicle.setUpdatedBy(actor);
            managedVehicle.setUpdatedTime(LocalDateTime.now());
            vehicleRepository.save(managedVehicle);
        }

        refreshShipments(touchedShipments);

        if (eventPublisher != null && !touchedShipments.isEmpty()) {
            try {
                eventPublisher.publishEvent(new ShipmentDeliveredEvent(
                        touchedShipments.stream()
                                .map(Shipment::getId)
                                .filter(Objects::nonNull)
                                .toList(),
                        now
                ));
            } catch (RuntimeException eventFailure) {
                // 合并修复：生产域是运输完成事实的下游观察者，不能反向撤销已落库的运输终态。
                log.error(
                        "Failed to publish production delivery event after assignment completion: assignmentId={}",
                        assignment.getId(),
                        eventFailure
                );
            }
        }
        if (!hasNodes(assignment) && nodeServiceObservationPublisher != null) {
            // Phase 7B：普通任务卸货没有节点对象，由唯一交付完成边界闭合 UNLOAD 服务事件。
            nodeServiceObservationPublisher.serviceCompleted(
                    assignment,
                    managedVehicle != null ? managedVehicle : vehicle,
                    null,
                    NodeServiceEpisode.ActionType.UNLOAD,
                    now
            );
        }
    }

    @Transactional
    public void rollbackAssignmentForRetry(
            Assignment assignment,
            Vehicle vehicle,
            Collection<ShipmentItem> items,
            String reason
    ) {
        Set<Shipment> touchedShipments = new LinkedHashSet<>();
        Collection<ShipmentItem> targetItems = items != null ? items : getAssignmentItems(assignment);
        for (ShipmentItem item : targetItems) {
            if (item == null || item.getStatus() == ShipmentItem.ShipmentItemStatus.DELIVERED
                    || item.getStatus() == ShipmentItem.ShipmentItemStatus.CANCELLED) {
                continue;
            }
            item.setAssignment(null);
            item.setStatus(ShipmentItem.ShipmentItemStatus.NOT_ASSIGNED);
            item.setUpdatedBy("Route planning rollback");
            item.setUpdatedTime(LocalDateTime.now());
            shipmentItemRepository.save(item);
            if (item.getShipment() != null) {
                touchedShipments.add(item.getShipment());
            }
        }

        Vehicle managedVehicle = resolveVehicle(vehicle, assignment);
        if (managedVehicle != null) {
            if (assignment != null) {
                managedVehicle.removeAssignment(assignment);
            }
            releaseVehicleStatus(managedVehicle,resolveTime(null));
            // Phase 1：回滚释放车辆时，吨制运行载重归零。
            managedVehicle.setCurrentLoadTonnes(0.0);
            managedVehicle.setCurrentVolumn(0.0);
            managedVehicle.setUpdatedBy("Route planning rollback");
            managedVehicle.setUpdatedTime(LocalDateTime.now());
            vehicleRepository.save(managedVehicle);
        }

        if (assignment != null) {
            assignment.setAssignedVehicle(null);
            assignment.setStatus(Assignment.AssignmentStatus.FAILED);
            if (driverConditions != null) driverConditions.recordEnd(assignment);
            assignment.setUpdatedBy(reason);
            assignment.setUpdatedTime(LocalDateTime.now());
            assignmentRepository.save(assignment);

            releaseDriverIfIdle(assignment, "Route planning rollback");
        }

        refreshShipments(touchedShipments);
    }

    @Transactional
    public void cancelAssignment(Assignment assignment, String reason, LocalDateTime simNow, String actor) {
        if (assignment == null || isClosedAssignment(assignment)) {
            return;
        }
        LocalDateTime now = resolveTime(simNow);
        Set<Shipment> touchedShipments = new LinkedHashSet<>();

        for (ShipmentItem item : getAssignmentItems(assignment)) {
            if (item == null || item.getStatus() == ShipmentItem.ShipmentItemStatus.DELIVERED) {
                continue;
            }
            item.setStatus(ShipmentItem.ShipmentItemStatus.CANCELLED);
            item.setUpdatedBy(actor);
            item.setUpdatedTime(LocalDateTime.now());
            shipmentItemRepository.save(item);
            if (item.getShipment() != null) {
                touchedShipments.add(item.getShipment());
            }
        }

        assignment.setStatus(Assignment.AssignmentStatus.CANCELLED);
        if (driverConditions != null) driverConditions.recordEnd(assignment);
        assignment.setEndTime(now);
        assignment.setUpdatedBy(reason != null ? reason : actor);
        assignment.setUpdatedTime(LocalDateTime.now());
        assignmentRepository.save(assignment);

        releaseDriverIfIdle(assignment, actor);

        Vehicle vehicle = resolveVehicle(null, assignment);
        if (vehicle != null) {
            vehicle.removeAssignment(assignment);
            releaseVehicleStatus(vehicle,now);
            // Phase 1：取消任务释放车辆时，吨制运行载重归零。
            vehicle.setCurrentLoadTonnes(0.0);
            vehicle.setCurrentVolumn(0.0);
            vehicle.setUpdatedBy(actor);
            vehicle.setUpdatedTime(LocalDateTime.now());
            vehicleRepository.save(vehicle);
            assignmentRepository.save(assignment);
        }

        refreshShipments(touchedShipments);
    }

    private void releaseVehicleStatus(Vehicle vehicle,LocalDateTime now) {
        // A cancelled/rolled-back task does not repair a scrapped vehicle or steal a reservation.
        if(vehicle.getCurrentStatus()!=Vehicle.VehicleStatus.SCRAPPED
                && vehicle.getCurrentStatus()!=Vehicle.VehicleStatus.RESERVED_REPLACEMENT)
            vehicle.transitionToStatus(Vehicle.VehicleStatus.IDLE,now,Duration.ZERO);
    }

    @Transactional
    public void cancelShipment(Shipment shipment, String reason, LocalDateTime simNow, String actor) {
        if (shipment == null || shipment.getId() == null
                || shipment.getStatus() == Shipment.ShipmentStatus.DELIVERED
                || shipment.getStatus() == Shipment.ShipmentStatus.CANCELLED) {
            return;
        }

        List<ShipmentItem> items = shipmentItemRepository.findByShipmentId(shipment.getId());
        Set<Assignment> assignments = new LinkedHashSet<>();
        for (ShipmentItem item : items) {
            if (item == null || item.getStatus() == ShipmentItem.ShipmentItemStatus.DELIVERED) {
                continue;
            }
            item.setStatus(ShipmentItem.ShipmentItemStatus.CANCELLED);
            item.setUpdatedBy(actor);
            item.setUpdatedTime(LocalDateTime.now());
            shipmentItemRepository.save(item);
            if (item.getAssignment() != null) {
                assignments.add(item.getAssignment());
            }
        }

        for (Assignment assignment : assignments) {
            cancelAssignment(assignment, reason, simNow, actor);
        }

        shipment.setStatus(Shipment.ShipmentStatus.CANCELLED);
        shipment.setUpdatedAt(LocalDateTime.now());
        shipment.setUpdatedBy(actor);
        shipmentRepository.save(shipment);
    }

    @Transactional
    public Shipment refreshShipmentStatus(Shipment shipment) {
        if (shipment == null || shipment.getId() == null) {
            return shipment;
        }

        // Assignment items may carry a detached Shipment proxy from an earlier
        // transaction. Always update the managed instance in this transaction.
        Long shipmentId = shipment.getId();
        shipment = shipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new IllegalStateException(
                        "Shipment not found while refreshing status: " + shipmentId));

        List<ShipmentItem> items = shipmentItemRepository.findByShipmentId(shipment.getId());
        if (items.isEmpty()) {
            shipment.setStatus(Shipment.ShipmentStatus.CREATED);
            shipment.setUpdatedAt(LocalDateTime.now());
            return shipmentRepository.save(shipment);
        }

        long cancelled = items.stream()
                .filter(item -> item.getStatus() == ShipmentItem.ShipmentItemStatus.CANCELLED)
                .count();
        List<ShipmentItem> effectiveItems = items.stream()
                .filter(item -> item.getStatus() != ShipmentItem.ShipmentItemStatus.CANCELLED)
                .toList();

        Shipment.ShipmentStatus nextStatus;
        if (effectiveItems.isEmpty() && cancelled > 0) {
            nextStatus = Shipment.ShipmentStatus.CANCELLED;
        } else if (!effectiveItems.isEmpty()
                && effectiveItems.stream().allMatch(item -> item.getStatus() == ShipmentItem.ShipmentItemStatus.DELIVERED)) {
            nextStatus = Shipment.ShipmentStatus.DELIVERED;
        } else if (effectiveItems.stream().anyMatch(item ->
                item.getStatus() == ShipmentItem.ShipmentItemStatus.IN_TRANSIT
                        || item.getStatus() == ShipmentItem.ShipmentItemStatus.DELIVERED)) {
            nextStatus = Shipment.ShipmentStatus.IN_TRANSIT;
        } else if (!effectiveItems.isEmpty()
                && effectiveItems.stream().allMatch(item -> item.getStatus() == ShipmentItem.ShipmentItemStatus.LOADED)) {
            nextStatus = Shipment.ShipmentStatus.PICKED_UP;
        } else if (effectiveItems.stream().anyMatch(item ->
                item.getStatus() == ShipmentItem.ShipmentItemStatus.ASSIGNED
                        || item.getStatus() == ShipmentItem.ShipmentItemStatus.LOADED)) {
            nextStatus = Shipment.ShipmentStatus.PLANNED;
        } else {
            nextStatus = Shipment.ShipmentStatus.CREATED;
        }

        shipment.setStatus(nextStatus);
        shipment.setUpdatedAt(LocalDateTime.now());
        return shipmentRepository.save(shipment);
    }

    private void refreshShipments(Set<Shipment> shipments) {
        if (shipments == null) {
            return;
        }
        shipments.stream()
                .filter(Objects::nonNull)
                .forEach(this::refreshShipmentStatus);
    }

    private Set<ShipmentItem> getAssignmentItems(Assignment assignment) {
        if (assignment == null || assignment.getShipmentItems() == null) {
            return new LinkedHashSet<>();
        }
        return new LinkedHashSet<>(assignment.getShipmentItems());
    }

    private boolean isTerminalItem(ShipmentItem item) {
        return item.getStatus() == ShipmentItem.ShipmentItemStatus.DELIVERED
                || item.getStatus() == ShipmentItem.ShipmentItemStatus.CANCELLED;
    }

    private boolean isActiveAssignment(Assignment assignment) {
        return assignment != null && assignment.getStatus() == Assignment.AssignmentStatus.IN_PROGRESS;
    }

    private boolean hasAssignedItems(Set<ShipmentItem> items) {
        if (items == null) {
            return false;
        }
        return items.stream()
                .filter(Objects::nonNull)
                .anyMatch(item -> item.getStatus() == ShipmentItem.ShipmentItemStatus.ASSIGNED);
    }

    private boolean hasNodes(Assignment assignment) {
        return assignment != null && assignment.getNodes() != null && !assignment.getNodes().isEmpty();
    }

    private NodeServiceEpisode.ActionType nodeServiceAction(AssignmentNode.NodeActionType actionType) {
        if (actionType == AssignmentNode.NodeActionType.LOAD) {
            return NodeServiceEpisode.ActionType.LOAD;
        }
        if (actionType == AssignmentNode.NodeActionType.UNLOAD) {
            return NodeServiceEpisode.ActionType.UNLOAD;
        }
        return null;
    }

    private AssignmentNode resolveCurrentNode(Assignment assignment) {
        List<AssignmentNode> nodes = orderedNodes(assignment);
        if (nodes.isEmpty()) {
            return null;
        }

        Integer idx = assignment.getCurrentActionIndex();
        if (idx != null && idx >= 0 && idx < nodes.size()) {
            AssignmentNode node = nodes.get(idx);
            if (node != null && !node.isCompleted()) {
                return node;
            }
        }

        return nodes.stream()
                .filter(Objects::nonNull)
                .filter(node -> !node.isCompleted())
                .findFirst()
                .orElse(null);
    }

    private List<AssignmentNode> orderedNodes(Assignment assignment) {
        if (!hasNodes(assignment)) {
            return new ArrayList<>();
        }
        List<AssignmentNode> nodes = new ArrayList<>(assignment.getNodes());
        nodes.sort(Comparator.comparing(
                AssignmentNode::getSequenceIndex,
                Comparator.nullsLast(Integer::compareTo)
        ));
        return nodes;
    }

    private void advanceNodeIndex(Assignment assignment) {
        List<AssignmentNode> nodes = orderedNodes(assignment);
        for (int i = 0; i < nodes.size(); i++) {
            AssignmentNode node = nodes.get(i);
            if (node != null && !node.isCompleted()) {
                assignment.setCurrentActionIndex(i);
                return;
            }
        }
        assignment.setCurrentActionIndex(nodes.size());
    }

    private double[] calculateCompletedNodeLoad(Assignment assignment) {
        double load = 0.0;
        double volume = 0.0;
        for (AssignmentNode node : orderedNodes(assignment)) {
            if (node == null || !node.isCompleted()) {
                continue;
            }
            // Phase 1：VRP 节点载重增量的单位明确为吨；负值表示卸货。
            load += safe(node.getWeightDeltaTonnes());
            volume += safe(node.getVolumeDelta());
        }
        return new double[]{Math.max(0.0, load), Math.max(0.0, volume)};
    }

    private double[] calculateLoadedItemLoad(Assignment assignment) {
        double load = 0.0;
        double volume = 0.0;
        for (ShipmentItem item : getAssignmentItems(assignment)) {
            if (item == null || item.getStatus() == null) {
                continue;
            }
            if (item.getStatus() == ShipmentItem.ShipmentItemStatus.LOADED
                    || item.getStatus() == ShipmentItem.ShipmentItemStatus.IN_TRANSIT) {
                // Phase 1：ShipmentItem.weight 在运输链中表示该货物项总吨数。
                load += safe(item.getWeightTonnes());
                volume += safe(item.getVolume());
            }
        }
        return new double[]{Math.max(0.0, load), Math.max(0.0, volume)};
    }

    private double safe(Double value) {
        return value != null ? value : 0.0;
    }

    private boolean shouldMarkTransportDriving(Vehicle vehicle) {
        if (vehicle == null || vehicle.getCurrentStatus() == null) {
            return true;
        }
        Vehicle.VehicleStatus status = vehicle.getCurrentStatus();
        return status == Vehicle.VehicleStatus.IDLE
                || status == Vehicle.VehicleStatus.ORDER_DRIVING
                || status == Vehicle.VehicleStatus.LOADING;
    }

    private boolean isClosedAssignment(Assignment assignment) {
        return assignment.getStatus() == Assignment.AssignmentStatus.COMPLETED
                || assignment.getStatus() == Assignment.AssignmentStatus.CANCELLED
                || assignment.getStatus() == Assignment.AssignmentStatus.FAILED;
    }

    private POI resolvePoi(POI poi) {
        if (poi == null || poi.getId() == null || entityManager == null) {
            return poi;
        }
        POI managedPoi = entityManager.find(POI.class, poi.getId());
        if (managedPoi == null) {
            throw new IllegalStateException("POI not found during transport lifecycle: " + poi.getId());
        }
        return managedPoi;
    }

    private Vehicle resolveVehicle(Vehicle vehicle, Assignment assignment) {
        if (vehicle != null && vehicle.getId() != null) {
            return vehicleRepository.findById(vehicle.getId()).orElse(vehicle);
        }
        if (assignment != null && assignment.getAssignedVehicle() != null
                && assignment.getAssignedVehicle().getId() != null) {
            return vehicleRepository.findById(assignment.getAssignedVehicle().getId())
                    .orElse(assignment.getAssignedVehicle());
        }
        return null;
    }

    private LocalDateTime resolveTime(LocalDateTime simNow) {
        // Phase 1：显式事件时间优先；生产缺省值来自 SimulationContext，保证业务时间只有一个权威源。
        if (simNow != null) {
            return simNow;
        }
        if (simulationContext != null) {
            return simulationContext.getCurrentSimTime();
        }
        // Phase 1：仅四参数测试构造器保留墙上时间退路，生产 Spring 构造器不会进入该分支。
        return LocalDateTime.now();
    }
}
