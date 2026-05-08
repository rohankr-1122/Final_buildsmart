package com.buildsmart.finance.controller;

import com.buildsmart.finance.dto.response.AssignedTaskResponse;
import com.buildsmart.finance.dto.response.AssignedTaskSyncResult;
import com.buildsmart.finance.entity.enums.AssignedTaskStatus;
import com.buildsmart.finance.service.AssignedTaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/finance/tasks")
@RequiredArgsConstructor
public class AssignedTaskController {

    private final AssignedTaskService assignedTaskService;

    @PostMapping("/sync")
    @PreAuthorize("hasAnyRole('FINANCE_OFFICER','ADMIN')")
    public ResponseEntity<AssignedTaskSyncResult> sync(
            @RequestHeader("Authorization") String authorization) {
        return ResponseEntity.ok(assignedTaskService.syncTasksFromPm(authorization));
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('FINANCE_OFFICER','ADMIN')")
    public ResponseEntity<List<AssignedTaskResponse>> getMyTasks(
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) AssignedTaskStatus status) {
        if (status != null) {
            return ResponseEntity.ok(assignedTaskService.getMyTasksByStatus(authorization, status));
        }
        return ResponseEntity.ok(assignedTaskService.getMyTasks(authorization));
    }

    @GetMapping("/project/{projectId}")
    @PreAuthorize("hasAnyRole('FINANCE_OFFICER','ADMIN')")
    public ResponseEntity<List<AssignedTaskResponse>> getMyTasksForProject(
            @RequestHeader("Authorization") String authorization,
            @PathVariable String projectId) {
        return ResponseEntity.ok(assignedTaskService.getMyTasksForProject(authorization, projectId));
    }

    /**
     * Submit a finance task to PM for approval. Local status moves to SUBMITTED;
     * PM's approve/reject decision arrives via /internal/approval-result.
     * Body MUST contain a non-blank 'description' field explaining the work done.
     */
    @PostMapping("/{assignedTaskId}/submit")
    @PreAuthorize("hasAnyRole('FINANCE_OFFICER','ADMIN')")
    public ResponseEntity<AssignedTaskResponse> submitTask(
            @RequestHeader("Authorization") String authorization,
            @PathVariable String assignedTaskId,
            @RequestBody java.util.Map<String, String> body) {
        // Description is mandatory: the finance officer must explain what they did
        // before PM can review the work in GET /api/approvals.
        if (body == null) {
            throw new IllegalArgumentException(
                    "Request body is required. Provide a 'description' explaining the work done.");
        }
        String description = body.getOrDefault("description", body.get("remarks"));
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException(
                    "'description' is required and must explain the work done before submission.");
        }
        return ResponseEntity.ok(assignedTaskService.submitTask(authorization, assignedTaskId, description));
    }

    /**
     * Internal callback invoked by PM (via Feign) after approve/reject.
     * Body: { "pmTaskId": "TASK001", "decision": "APPROVED|REJECTED", "rejectionReason": "..." }
     * Open in SecurityConfig — service-to-service only.
     */
    @PatchMapping("/internal/approval-result")
    public ResponseEntity<AssignedTaskResponse> approvalResult(
            @RequestBody java.util.Map<String, String> payload) {
        String pmTaskId = payload.get("pmTaskId");
        String decision = payload.get("decision");
        String rejectionReason = payload.get("rejectionReason");
        if (pmTaskId == null || pmTaskId.isBlank() || decision == null || decision.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(assignedTaskService.handleApprovalResult(pmTaskId, decision, rejectionReason));
    }
}
