package com.buildsmart.finance.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * Feign client for the dedicated Notification microservice (FEATURE SET 6).
 *
 * Finance pushes the following events fire-and-forget:
 *   - BUDGET_APPROVED
 *   - BUDGET_REJECTED
 *   - EXPENSE_APPROVED
 *   - EXPENSE_REJECTED
 *
 * The Notification service exposes POST /api/notifications without auth so
 * service-to-service calls do not need a JWT.
 */
@FeignClient(
        name = "notification-service",
        contextId = "financeNotificationClient",
        fallback = NotificationServiceClientFallback.class
)
public interface NotificationServiceClient {

    @PostMapping("/api/notifications")
    void create(@RequestBody NotificationPayload payload);

    /**
     * Mirror of the notification-service NotificationRequest DTO. Field names
     * MUST stay identical so Jackson maps each field correctly on the wire.
     */
    record NotificationPayload(
            String eventType,
            String message,
            String fromService,
            String fromRole,
            Long fromDepartmentId,
            String toRole,
            Long toDepartmentId,
            String referenceId,
            String payload
    ) {}
}
