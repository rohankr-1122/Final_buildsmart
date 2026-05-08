package com.buildsmart.finance.controller;

import com.buildsmart.finance.entity.Budget;
import com.buildsmart.finance.repository.BudgetRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Service-to-service status query endpoint for the new
 *   Resource → Finance budget → Allocation
 * flow. Resource-allocation calls this just before creating an allocation
 * to confirm that Finance has approved the budget for a given
 * {@code (projectId, resourceId)} pair.
 *
 * <p>The previous design relied on a notification arriving from Finance into
 * the notification-service (and was unreliable). This endpoint replaces that
 * with an authoritative pull from Finance's database, identified by
 * (projectId, resourceId) — no allocationId is involved.</p>
 *
 * <p>Path: GET /api/finance/budget/status?projectId=…&amp;resourceId=…</p>
 *
 * <p>Open in SecurityConfig — service-to-service only.</p>
 *
 * <p>Response:
 * <pre>
 * {
 *   "projectId":  "PRJ001",
 *   "resourceId": "RES001",
 *   "found":      true,
 *   "budgetId":   "BUD-…",
 *   "status":     "APPROVED" | "REJECTED" | "SUBMITTED" | "DRAFT" | "COMPLETED",
 *   "approved":   true,
 *   "rejectionReason": "..."   (only when REJECTED)
 * }
 * </pre>
 * If no budget row exists for the pair: {@code found=false, approved=false}.
 * </p>
 */
@RestController
@RequestMapping("/api/finance/budget")
@RequiredArgsConstructor
@Slf4j
public class ResourceBudgetStatusController {

    private final BudgetRepository budgetRepository;

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus(
            @RequestParam("projectId") String projectId,
            @RequestParam("resourceId") String resourceId) {

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", projectId);
        body.put("resourceId", resourceId);

        if (projectId == null || projectId.isBlank()
                || resourceId == null || resourceId.isBlank()) {
            body.put("found", false);
            body.put("approved", false);
            body.put("status", null);
            body.put("message", "projectId and resourceId are required.");
            return ResponseEntity.ok(body);
        }

        List<Budget> rows =
                budgetRepository.findLatestByProjectIdAndResourceId(projectId, resourceId);
        if (rows == null || rows.isEmpty()) {
            body.put("found", false);
            body.put("approved", false);
            body.put("status", null);
            body.put("message", "No budget request found for this (projectId, resourceId) pair.");
            return ResponseEntity.ok(body);
        }

        Budget latest = rows.get(0);
        boolean approved = latest.getStatus() != null
                && "APPROVED".equalsIgnoreCase(latest.getStatus().name());

        body.put("found", true);
        body.put("budgetId", latest.getBudgetId());
        body.put("status", latest.getStatus() != null ? latest.getStatus().name() : null);
        body.put("approved", approved);
        if (latest.getRejectionReason() != null && !latest.getRejectionReason().isBlank()) {
            body.put("rejectionReason", latest.getRejectionReason());
        }
        log.info("Budget status for ({}, {}): {} (budgetId={})",
                projectId, resourceId, latest.getStatus(), latest.getBudgetId());
        return ResponseEntity.ok(body);
    }
}
