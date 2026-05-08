package com.buildsmart.finance.controller;

import com.buildsmart.finance.dto.request.BudgetApprovalCheckRequest;
import com.buildsmart.finance.dto.response.BudgetApprovalCheckResponse;
import com.buildsmart.finance.entity.Budget;
import com.buildsmart.finance.repository.BudgetRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/**
 * Synchronous budget availability check endpoint, consumed by the
 * Resource Allocation service before it creates an allocation.
 *
 * Path: POST /api/budget/approve
 *
 * Added for FEATURE SET 1 to fix the long-standing endpoint mismatch
 * where Resource Allocation's FinanceServiceClient calls
 * /api/budget/approve but Finance only exposed /api/budgets/{id}/approval.
 *
 * Behaviour:
 *  - Sums all APPROVED budgets for the project.
 *  - Subtracts already-recorded actualAmount across those budgets.
 *  - Returns approved=true if the requested totalCost fits within the remaining
 *    headroom; otherwise approved=false with a clear rejection reason.
 *
 * Read-only — does NOT mutate budget records. The Resource Allocation flow
 * decides whether to proceed; if it proceeds, the actual expense is recorded
 * via the existing Expense lifecycle.
 */
@RestController
@RequestMapping("/api/budget")
@RequiredArgsConstructor
@Slf4j
public class BudgetApprovalCheckController {

    private final BudgetRepository budgetRepository;

    @PostMapping("/approve")
    public ResponseEntity<BudgetApprovalCheckResponse> checkBudgetApproval(
            @RequestBody BudgetApprovalCheckRequest request) {

        log.info("POST /api/budget/approve - allocationId={}, projectId={}, totalCost={}",
                request.getAllocationId(), request.getProjectId(), request.getTotalCost());

        // Defensive validation — never fail with a 500 for a synchronous check.
        if (request.getProjectId() == null || request.getProjectId().isBlank()) {
            return ResponseEntity.ok(BudgetApprovalCheckResponse.builder()
                    .approved(false)
                    .message("projectId is required for budget approval check.")
                    .allocationId(request.getAllocationId())
                    .build());
        }
        if (request.getTotalCost() == null || request.getTotalCost() <= 0.0) {
            return ResponseEntity.ok(BudgetApprovalCheckResponse.builder()
                    .approved(false)
                    .message("totalCost must be a positive number.")
                    .projectId(request.getProjectId())
                    .allocationId(request.getAllocationId())
                    .build());
        }

        List<Budget> approvedBudgets =
                budgetRepository.findApprovedBudgetsByProjectId(request.getProjectId());

        if (approvedBudgets.isEmpty()) {
            String reason = "No APPROVED budget exists for project " + request.getProjectId()
                    + ". Allocation cannot proceed until Finance has at least one approved budget.";
            log.warn(reason);
            return ResponseEntity.ok(BudgetApprovalCheckResponse.builder()
                    .approved(false)
                    .message(reason)
                    .projectId(request.getProjectId())
                    .allocationId(request.getAllocationId())
                    .build());
        }

        // Compute available headroom = sum(plannedAmount) - sum(actualAmount).
        BigDecimal totalPlanned = BigDecimal.ZERO;
        BigDecimal totalSpent   = BigDecimal.ZERO;
        for (Budget b : approvedBudgets) {
            if (b.getPlannedAmount() != null) {
                totalPlanned = totalPlanned.add(b.getPlannedAmount());
            }
            if (b.getActualAmount() != null) {
                totalSpent = totalSpent.add(b.getActualAmount());
            }
        }
        BigDecimal available = totalPlanned.subtract(totalSpent);
        BigDecimal requested = BigDecimal.valueOf(request.getTotalCost());

        if (requested.compareTo(available) > 0) {
            String reason = String.format(
                    "Requested cost %s exceeds remaining approved budget %s for project %s.",
                    requested, available, request.getProjectId());
            log.warn(reason);
            return ResponseEntity.ok(BudgetApprovalCheckResponse.builder()
                    .approved(false)
                    .message(reason)
                    .projectId(request.getProjectId())
                    .allocationId(request.getAllocationId())
                    .build());
        }

        log.info("Budget approval check OK for project {}: requested={}, available={}",
                request.getProjectId(), requested, available);
        return ResponseEntity.ok(BudgetApprovalCheckResponse.builder()
                .approved(true)
                .message("Budget approval granted.")
                .projectId(request.getProjectId())
                .allocationId(request.getAllocationId())
                .approvedAmount(request.getTotalCost())
                .build());
    }
}
