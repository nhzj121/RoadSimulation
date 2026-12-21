package org.example.roadsimulation.dto;

import org.example.roadsimulation.entity.Assignment.AssignmentStatus;
import org.example.roadsimulation.service.DriverConditionService.Condition;

import java.time.LocalDateTime;

/** 普通仿真任务内的不可变行为记录。路段从 0 编号，进度范围为 [0, 1]。 */
public record DriverBehaviorEvent(
        String runId, long assignmentId, long vehicleId, long driverId, String driverName,
        long sequence, Type eventType, Condition previousCondition, Condition currentCondition,
        int legIndex, double legProgress, double legExecutedDistanceMeters, long totalDrivingSeconds,
        LocalDateTime simulationTime, Long restDurationSeconds, AssignmentStatus endReason
) {
    public enum Type {
        TASK_STARTED, CONDITION_CHANGED, REST_STARTED, REST_ENDED, ARRIVAL_RECOVERED, DRIVER_CHANGED, TASK_ENDED
    }
}
