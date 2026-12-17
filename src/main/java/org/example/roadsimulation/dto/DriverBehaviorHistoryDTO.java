package org.example.roadsimulation.dto;

import java.util.List;

public record DriverBehaviorHistoryDTO(String runId, long assignmentId, boolean completed,
                                       long latestSequence, List<DriverBehaviorEvent> events) {
    public record Cursor(Long assignmentId, long afterSequence) {}
    public record Query(String runId, List<Cursor> assignments) {}
    public record Batch(String runId, List<DriverBehaviorHistoryDTO> assignments) {}
}
