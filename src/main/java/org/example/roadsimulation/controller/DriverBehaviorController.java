package org.example.roadsimulation.controller;

import org.example.roadsimulation.dto.DriverBehaviorHistoryDTO;
import org.example.roadsimulation.dto.DriverBehaviorHistoryDTO.*;
import org.example.roadsimulation.service.DriverBehaviorHistoryService;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/simulation/driver-behaviors")
public class DriverBehaviorController {
    private final DriverBehaviorHistoryService history;

    public DriverBehaviorController(DriverBehaviorHistoryService history) {
        this.history = history;
    }

    @GetMapping("/{assignmentId}")
    public DriverBehaviorHistoryDTO get(@PathVariable("assignmentId") long assignmentId,
            @RequestParam(value = "afterSequence", defaultValue = "0") long afterSequence,
            @RequestParam(value = "runId", required = false) String runId) {
        return history.query(runId, List.of(new Cursor(assignmentId, afterSequence))).assignments().get(0);
    }

    @PostMapping("/query")
    public Batch query(@RequestBody Query query) {
        if (query.runId() == null || query.runId().isBlank()) throw new IllegalArgumentException("批量查询需要仿真批次");
        return history.query(query.runId(), query.assignments());
    }
}
