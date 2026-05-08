package com.buildsmart.finance.service.impl;

import com.buildsmart.finance.client.PmNotificationClient;
import com.buildsmart.finance.client.PmTaskSubmissionClient;
import com.buildsmart.finance.client.UserClient;
import com.buildsmart.finance.client.dto.PmNotificationDto;
import com.buildsmart.finance.dto.response.AssignedTaskResponse;
import com.buildsmart.finance.dto.response.AssignedTaskSyncResult;
import com.buildsmart.finance.entity.AssignedTask;
import com.buildsmart.finance.entity.enums.AssignedTaskStatus;
import com.buildsmart.finance.repository.AssignedTaskRepository;
import com.buildsmart.finance.service.AssignedTaskService;
import com.buildsmart.finance.util.IdGenerator;
import com.buildsmart.finance.util.JwtUtil;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class AssignedTaskServiceImpl implements AssignedTaskService {

    private final AssignedTaskRepository assignedTaskRepository;
    private final PmNotificationClient pmNotificationClient;
    private final PmTaskSubmissionClient pmTaskSubmissionClient;
    private final UserClient userClient;
    private final JwtUtil jwtUtil; // kept for any other callers; userId now comes from IAM profile

    @Override
    public AssignedTaskSyncResult syncTasksFromPm(String authorizationHeader) {
        // The IAM-issued JWT does not include a "userId" claim — only sub (email) and role.
        // Resolve the userId by calling IAM's /users/profile endpoint (same approach Safety/Vendor use).
        String currentUserId = resolveUserIdFromIam(authorizationHeader);

        List<PmNotificationDto> pmNotifications;
        try {
            pmNotifications = pmNotificationClient.getNotificationsTo(currentUserId, authorizationHeader);
        } catch (FeignException e) {
            log.warn("Could not reach project-service to sync tasks: {}", e.getMessage());
            pmNotifications = List.of();
        }

        int newCount = 0;
        int existedCount = 0;
        List<AssignedTaskResponse> newTasks = new ArrayList<>();

        for (PmNotificationDto notif : pmNotifications) {
            if (!"TASK_ASSIGNED".equals(notif.type())) continue;
            if (notif.relatedTaskId() == null || notif.relatedTaskId().isBlank()) continue;

            if (assignedTaskRepository.existsByPmNotificationId(notif.notificationId())) {
                existedCount++;
                continue;
            }
            if (assignedTaskRepository.existsByPmTaskId(notif.relatedTaskId())) {
                existedCount++;
                continue;
            }

            AssignedTask last = assignedTaskRepository.findTopByOrderByIdDesc();
            String newId = IdGenerator.nextAssignedTaskId(last == null ? null : last.getId());

            AssignedTask task = AssignedTask.builder()
                    .id(newId)
                    .pmTaskId(notif.relatedTaskId())
                    .pmNotificationId(notif.notificationId())
                    .projectId(notif.projectId() != null ? notif.projectId() : "")
                    .assignedTo(currentUserId)
                    .assignedBy(notif.notificationFrom() != null ? notif.notificationFrom() : "")
                    .description(buildDescription(notif))
                    .status(AssignedTaskStatus.PENDING)
                    .syncedAt(LocalDateTime.now())
                    .build();

            assignedTaskRepository.save(task);
            newCount++;

            newTasks.add(toResponse(task));
        }

        log.info("Task sync for finance officer {}: {} new, {} already existed", currentUserId, newCount, existedCount);
        return new AssignedTaskSyncResult(newCount, existedCount, newTasks);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AssignedTaskResponse> getMyTasks(String authorizationHeader) {
        String currentUserId = currentUserId(authorizationHeader);
        return assignedTaskRepository
                .findByAssignedToOrderBySyncedAtDesc(currentUserId)
                .stream().map(this::toResponse).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<AssignedTaskResponse> getMyTasksByStatus(String authorizationHeader, AssignedTaskStatus status) {
        String currentUserId = currentUserId(authorizationHeader);
        return assignedTaskRepository
                .findByAssignedToAndStatusOrderBySyncedAtDesc(currentUserId, status)
                .stream().map(this::toResponse).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<AssignedTaskResponse> getMyTasksForProject(String authorizationHeader, String projectId) {
        String currentUserId = currentUserId(authorizationHeader);
        return assignedTaskRepository
                .findByAssignedToAndProjectId(currentUserId, projectId)
                .stream().map(this::toResponse).toList();
    }

    /**
     * Submits a finance officer's assigned task to PM for approval.
     * Local status moves to SUBMITTED (clear any prior rejection reason);
     * PM creates an ApprovalRequest visible at GET /api/approvals.
     * The PM approve/reject decision arrives via the approval-result callback.
     */
    @Override
    public AssignedTaskResponse submitTask(String authorizationHeader, String assignedTaskId, String remarks) {
        String currentUser = currentUserId(authorizationHeader);

        // Accept either the local id (e.g. FAT001) or the pmTaskId (e.g. FN003).
        AssignedTask task = assignedTaskRepository.findById(assignedTaskId)
                .or(() -> assignedTaskRepository.findByPmTaskId(assignedTaskId))
                .orElseThrow(() -> new IllegalArgumentException(
                        "AssignedTask not found: " + assignedTaskId));

        if (!currentUser.equals(task.getAssignedTo())) {
            throw new IllegalStateException("Only the assigned finance officer may submit this task.");
        }

        if (task.getStatus() == AssignedTaskStatus.COMPLETED
                || task.getStatus() == AssignedTaskStatus.SUBMITTED) {
            return toResponse(task);
        }

        task.setStatus(AssignedTaskStatus.SUBMITTED);
        task.setRejectionReason(null);
        AssignedTask saved = assignedTaskRepository.save(task);

        try {
            String description = (remarks != null && !remarks.isBlank())
                    ? remarks
                    : "Finance task submitted by " + currentUser;
            pmTaskSubmissionClient.submitTaskForApproval(
                    saved.getPmTaskId(),
                    java.util.Map.of("description", description),
                    authorizationHeader);
            log.info("PM submission accepted for finance task {} (pmTaskId={})",
                    saved.getId(), saved.getPmTaskId());
        } catch (Exception ex) {
            log.warn("Could not submit PM task {} for approval: {}",
                    saved.getPmTaskId(), ex.getMessage());
        }

        return toResponse(saved);
    }

    /**
     * Handles the approval-result callback from PM after the assigned task
     * has been approved or rejected.
     * APPROVED → status = COMPLETED, completedAt = now, rejectionReason cleared
     * REJECTED → status = REJECTED, rejectionReason populated
     */
    @Override
    public AssignedTaskResponse handleApprovalResult(String pmTaskId, String decision, String rejectionReason) {
        AssignedTask task = assignedTaskRepository.findByPmTaskId(pmTaskId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "AssignedTask not found for pmTaskId: " + pmTaskId));

        boolean approved = "APPROVED".equalsIgnoreCase(decision);
        if (approved) {
            task.setStatus(AssignedTaskStatus.COMPLETED);
            task.setCompletedAt(LocalDateTime.now());
            task.setRejectionReason(null);
        } else {
            task.setStatus(AssignedTaskStatus.REJECTED);
            task.setRejectionReason(rejectionReason);
            task.setCompletedAt(null);
        }
        AssignedTask saved = assignedTaskRepository.save(task);
        log.info("Finance AssignedTask {} updated to {} via PM callback (pmTaskId={})",
                saved.getId(), saved.getStatus(), pmTaskId);
        return toResponse(saved);
    }

    private String buildDescription(PmNotificationDto notif) {
        String base = notif.title() != null ? notif.title() : "";
        if (notif.message() != null && !notif.message().isBlank()) {
            base = notif.message();
        }
        return base.length() > 1000 ? base.substring(0, 1000) : base;
    }

    private AssignedTaskResponse toResponse(AssignedTask task) {
        return new AssignedTaskResponse(
                task.getId(),
                task.getPmTaskId(),
                task.getPmNotificationId(),
                task.getProjectId(),
                task.getAssignedTo(),
                task.getAssignedBy(),
                task.getDescription(),
                task.getStatus(),
                task.getLinkedEntityId(),
                task.getSyncedAt(),
                task.getCompletedAt(),
                task.getRejectionReason()
        );
    }

    private String currentUserId(String authorizationHeader) {
        return resolveUserIdFromIam(authorizationHeader);
    }

    /**
     * Calls IAM's /users/profile endpoint to resolve the userId for the
     * holder of the JWT. The JWT issued by IAM does not embed userId as a
     * claim — only email (sub) and role — so we fetch it from the IAM service.
     */
    private String resolveUserIdFromIam(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new IllegalStateException("Missing Authorization header");
        }
        try {
            UserClient.IamProfileResponse profile = userClient.getCurrentUserProfile(authorizationHeader);
            if (profile == null || profile.data() == null
                    || profile.data().userId() == null || profile.data().userId().isBlank()) {
                throw new IllegalStateException("IAM profile did not return a userId");
            }
            return profile.data().userId();
        } catch (feign.FeignException ex) {
            throw new IllegalStateException("Could not resolve userId from IAM: " + ex.getMessage(), ex);
        }
    }
}
