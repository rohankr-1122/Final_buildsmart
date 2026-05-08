package com.buildsmart.vendor.service.impl;

import com.buildsmart.vendor.dto.response.DeliveryResponse;
import com.buildsmart.vendor.dto.request.DeliveryRequest;
import com.buildsmart.vendor.enums.DeliveryStatus;
import com.buildsmart.vendor.exception.CustomExceptions.DeliveryNotFoundException;
import com.buildsmart.vendor.entity.Delivery;
import com.buildsmart.vendor.repository.DeliveryRepository;
import com.buildsmart.vendor.service.DeliveryService;
import com.buildsmart.vendor.util.IdGeneratorUtil;
import com.buildsmart.vendor.validator.DeliveryValidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.List;

@Service
public class DeliveryServiceImpl implements DeliveryService {

    @Autowired
    private DeliveryRepository deliveryRepository;

    @Autowired
    private DeliveryValidator deliveryValidator;

    @Autowired
    private com.buildsmart.vendor.repository.ContractRepository contractRepository;

    @Autowired
    private com.buildsmart.vendor.validator.ProjectDateValidator projectDateValidator;

    /**
     * FEATURE SET 2 — Vendor pushes dispatched deliveries to SiteOps so the
     * Site Officer can later confirm physical receipt. Marked optional so the
     * service still starts if SiteOps is not registered (e.g. unit tests).
     */
    @Autowired(required = false)
    private com.buildsmart.vendor.client.SiteOpsClient siteOpsClient;

    /**
     * Vendor notification service used to surface the Site Officer's confirmation
     * outcome (RECEIVED / NOT_RECEIVED) on the vendor's dashboard.
     * Marked optional so unit tests / startup without the bean still work.
     */
    @Autowired(required = false)
    private com.buildsmart.vendor.service.VendorNotificationService vendorNotificationService;

    private static final org.slf4j.Logger deliveryLog =
            org.slf4j.LoggerFactory.getLogger(DeliveryServiceImpl.class);

    @Override
    public Page<DeliveryResponse> getAllDeliveries(Pageable pageable) {
        // Auto-sync from siteops on every read so the listing always reflects
        // the Site Officer's confirmation, even when the original push from
        // siteops to vendor was lost. Sync is best-effort per row.
        return deliveryRepository.findAll(pageable)
                .map(this::syncFromSiteOps)
                .map(this::toDTO);
    }

    @Override
    public DeliveryResponse getDeliveryById(String id) {
        Delivery delivery = deliveryRepository.findById(id)
                .orElseThrow(() -> new DeliveryNotFoundException(id));
        // Pull the latest site outcome from siteops and merge it in. Best-effort:
        // any failure leaves the vendor row exactly as it was.
        delivery = syncFromSiteOps(delivery);
        return toDTO(delivery);
    }

    @Override
    public List<DeliveryResponse> getDeliveriesByContractId(String contractId) {
        List<Delivery> deliveries = deliveryRepository.findByContractId(contractId);
        List<DeliveryResponse> dtoList = new ArrayList<>();
        for (Delivery delivery : deliveries) {
            dtoList.add(toDTO(syncFromSiteOps(delivery)));
        }
        return dtoList;
    }

    @Override
    public List<DeliveryResponse> getDeliveriesByStatus(DeliveryStatus status) {
        List<Delivery> deliveries = deliveryRepository.findByStatus(status);
        List<DeliveryResponse> dtoList = new ArrayList<>();
        for (Delivery delivery : deliveries) {
            dtoList.add(toDTO(syncFromSiteOps(delivery)));
        }
        return dtoList;
    }

    /**
     * Auto-sync helper — pulls the Site Officer's confirmation from siteops via
     * the GET /internal/deliveries/{id}/site-status endpoint and applies it to
     * the local Delivery row when:
     *   - siteops knows about this delivery (known=true), AND
     *   - siteops has a non-null siteStatus (RECEIVED or NOT_RECEIVED), AND
     *   - the local Delivery.status is different from siteops's siteStatus.
     *
     * On any failure (siteops unreachable, parse error, etc.) the local row is
     * returned untouched. Notifies the vendor via VendorNotificationService
     * the first time a fresh confirmation lands so the vendor's feed stays
     * up to date even when the original push was missed.
     */
    private Delivery syncFromSiteOps(Delivery delivery) {
        if (siteOpsClient == null || delivery == null || delivery.getDeliveryId() == null) {
            return delivery;
        }
        try {
            com.buildsmart.vendor.client.SiteOpsClient.SiteStatusResponse remote =
                    siteOpsClient.getSiteStatus(delivery.getDeliveryId());
            if (remote == null || !remote.known()
                    || remote.siteStatus() == null || remote.siteStatus().isBlank()) {
                return delivery;
            }
            DeliveryStatus remoteStatus;
            try {
                remoteStatus = DeliveryStatus.valueOf(remote.siteStatus().trim().toUpperCase());
            } catch (IllegalArgumentException badEnum) {
                deliveryLog.warn("Ignoring unknown siteStatus '{}' from siteops for delivery {}.",
                        remote.siteStatus(), delivery.getDeliveryId());
                return delivery;
            }
            // Only RECEIVED / NOT_RECEIVED are valid site outcomes; ignore others
            // so we never overwrite the vendor's PENDING/IN_TRANSIT/DELIVERED states
            // with a non-confirmation value pulled from siteops.
            if (remoteStatus != DeliveryStatus.RECEIVED
                    && remoteStatus != DeliveryStatus.NOT_RECEIVED) {
                return delivery;
            }
            if (remoteStatus == delivery.getStatus()) {
                return delivery; // already in sync — nothing to do
            }
            // Apply the site outcome. The mirrored row IS the vendor's source of
            // record now that the site has confirmed; we save and notify.
            DeliveryStatus previousStatus = delivery.getStatus();
            delivery.setStatus(remoteStatus);
            Delivery saved = deliveryRepository.save(delivery);
            deliveryLog.info("Auto-sync: delivery {} status {} → {} from siteops",
                    saved.getDeliveryId(), previousStatus, remoteStatus);
            // Best-effort vendor notification so the vendor's feed reflects the
            // newly synced outcome (mirrors what confirmFromSite already does).
            notifyVendorOfSiteConfirmation(saved, remoteStatus, remote.siteRemarks());
            return saved;
        } catch (Exception ex) {
            deliveryLog.warn("syncFromSiteOps failed for delivery {} (siteops unreachable or error): {}",
                    delivery.getDeliveryId(), ex.getMessage());
            return delivery;
        }
    }

    @Override
    public DeliveryResponse createDelivery(DeliveryRequest request) {
        deliveryValidator.validate(request);

        // Project-window enforcement (Item #3): delivery date must fall inside
        // the parent project's window (resolved via the contract).
        com.buildsmart.vendor.entity.Contract parentContract =
                contractRepository.findById(request.getContractId()).orElse(null);
        if (parentContract != null && parentContract.getProjectId() != null) {
            projectDateValidator.validateDateWithinProject(
                    parentContract.getProjectId(), request.getDate(), "Delivery date");
        }

        String lastId = deliveryRepository.findTopByOrderByDeliveryIdDesc()
                .map(Delivery::getDeliveryId)
                .orElse(null);
        Delivery delivery = new Delivery();
        delivery.setDeliveryId(IdGeneratorUtil.nextDeliveryId(lastId));
        delivery.setContractId(request.getContractId());
        delivery.setDate(request.getDate());
        delivery.setItem(request.getItem());
        delivery.setQuantity(request.getQuantity());
        delivery.setStatus(request.getStatus());
        Delivery saved = deliveryRepository.save(delivery);

        // FEATURE SET 2 step 1 — push delivery to SiteOps when it leaves the
        // vendor (PENDING / IN_TRANSIT / DELIVERED). Fire-and-forget.
        notifySiteOpsOfDispatch(saved);

        return toDTO(saved);
    }

    /**
     * Helper — push the new delivery to SiteOps so the Site Officer can confirm
     * receipt. Fire-and-forget; failures are logged and absorbed.
     */
    private void notifySiteOpsOfDispatch(Delivery delivery) {
        if (siteOpsClient == null) return;
        try {
            siteOpsClient.notifyDeliveryDispatched(
                    new com.buildsmart.vendor.client.SiteOpsClient.DeliveryDispatchPayload(
                            delivery.getDeliveryId(),
                            delivery.getContractId(),
                            delivery.getItem(),
                            delivery.getQuantity(),
                            delivery.getDate(),
                            delivery.getStatus() != null ? delivery.getStatus().name() : null
                    ));
            deliveryLog.info("Dispatched delivery {} to SiteOps", delivery.getDeliveryId());
        } catch (Exception ex) {
            deliveryLog.warn("Could not push delivery {} to SiteOps: {}",
                    delivery.getDeliveryId(), ex.getMessage());
        }
    }

    @Override
    public DeliveryResponse updateDelivery(String id, DeliveryRequest request) {
        deliveryValidator.validate(request);

        // Project-window enforcement (Item #3): updated delivery date must
        // remain inside the project window.
        com.buildsmart.vendor.entity.Contract parentContract =
                contractRepository.findById(request.getContractId()).orElse(null);
        if (parentContract != null && parentContract.getProjectId() != null) {
            projectDateValidator.validateDateWithinProject(
                    parentContract.getProjectId(), request.getDate(), "Delivery date");
        }

        Delivery existing = deliveryRepository.findById(id)
                .orElseThrow(() -> new DeliveryNotFoundException(id));
        existing.setContractId(request.getContractId());
        existing.setDate(request.getDate());
        existing.setItem(request.getItem());
        existing.setQuantity(request.getQuantity());
        existing.setStatus(request.getStatus());
        Delivery updated = deliveryRepository.save(existing);
        return toDTO(updated);
    }

    @Override
    public void deleteDelivery(String id) {
        deliveryRepository.deleteById(id);
    }

    /**
     * Force-pull the Site Officer's outcome for a single delivery from siteops
     * and persist it on the local vendor row. Useful when a vendor admin wants
     * to refresh status without going through a read.
     */
    @Override
    public DeliveryResponse pullSiteStatus(String deliveryId) {
        Delivery delivery = deliveryRepository.findById(deliveryId)
                .orElseThrow(() -> new DeliveryNotFoundException(deliveryId));
        Delivery synced = syncFromSiteOps(delivery);
        return toDTO(synced);
    }

    /**
     * FEATURE SET 2 step 2 — Site → Vendor callback handler.
     * Validates that the new status is one of the two terminal site states,
     * persists it on the vendor row, and returns the updated DTO.
     */
    @Override
    public DeliveryResponse confirmFromSite(String id, DeliveryStatus status, String remarks) {
        if (status != DeliveryStatus.RECEIVED && status != DeliveryStatus.NOT_RECEIVED) {
            throw new IllegalArgumentException(
                    "Site can only confirm RECEIVED or NOT_RECEIVED. Got: " + status);
        }
        Delivery delivery = deliveryRepository.findById(id)
                .orElseThrow(() -> new DeliveryNotFoundException(id));

        // Persist the new status reported by the Site Officer. We deliberately do
        // NOT add a new column for site remarks to keep the schema migration-free;
        // remarks are propagated through the notification message body instead.
        delivery.setStatus(status);
        Delivery saved = deliveryRepository.save(delivery);
        deliveryLog.info("Site confirmed delivery {} as {}{}",
                id, status,
                (remarks != null && !remarks.isBlank()) ? " (remarks: " + remarks + ")" : "");

        // Surface the outcome on the vendor's notification feed so the vendor
        // immediately sees what the Site Officer reported. Fire-and-forget:
        // failures here must never roll back the delivery status update.
        notifyVendorOfSiteConfirmation(saved, status, remarks);

        return toDTO(saved);
    }

    /**
     * Creates a vendor notification describing the Site Officer's confirmation.
     * RECEIVED   -> APPROVAL_ACCEPTED type (closest existing semantic of "accepted")
     * NOT_RECEIVED -> APPROVAL_REJECTED type ("rejected"); remarks are mandatory in
     *                 that case from a UX perspective and are echoed in the message.
     *
     * The vendorId is resolved through the linked Contract. If neither the
     * contract nor the vendorId can be located the notification step is silently
     * skipped — the delivery status update has already been persisted above.
     */
    private void notifyVendorOfSiteConfirmation(Delivery delivery,
                                                DeliveryStatus status,
                                                String remarks) {
        if (vendorNotificationService == null) {
            deliveryLog.debug("VendorNotificationService bean not present; skipping notification for delivery {}",
                    delivery.getDeliveryId());
            return;
        }
        try {
            String vendorId = resolveVendorIdViaContract(delivery.getContractId());
            if (vendorId == null || vendorId.isBlank()) {
                deliveryLog.warn("Could not resolve vendorId for delivery {} (contractId={}) — notification skipped.",
                        delivery.getDeliveryId(), delivery.getContractId());
                return;
            }
            boolean accepted = status == DeliveryStatus.RECEIVED;
            String title = accepted
                    ? "Delivery Received: " + delivery.getDeliveryId()
                    : "Delivery NOT Received: " + delivery.getDeliveryId();
            String message = accepted
                    ? String.format(
                            "Site Officer has confirmed delivery %s as RECEIVED.%s",
                            delivery.getDeliveryId(),
                            (remarks != null && !remarks.isBlank())
                                    ? " Remarks: " + remarks : "")
                    : String.format(
                            "Site Officer reported delivery %s as NOT RECEIVED. Reason: %s. " +
                            "Please follow up to redispatch.",
                            delivery.getDeliveryId(),
                            (remarks != null && !remarks.isBlank()) ? remarks : "(no reason provided)");

            vendorNotificationService.createNotification(
                    vendorId,
                    null, // projectId — unknown at this point; contract may have it
                    null, // taskId — N/A
                    title,
                    message,
                    accepted
                            ? com.buildsmart.vendor.enums.VendorNotificationType.APPROVAL_ACCEPTED
                            : com.buildsmart.vendor.enums.VendorNotificationType.APPROVAL_REJECTED
            );
            deliveryLog.info("Vendor {} notified of delivery {} site outcome {}",
                    vendorId, delivery.getDeliveryId(), status);
        } catch (Exception ex) {
            deliveryLog.warn("Failed to create vendor notification for delivery {} site confirmation: {}",
                    delivery.getDeliveryId(), ex.getMessage());
        }
    }

    /** Looks up the vendorId from the Contract row referenced by the delivery. */
    private String resolveVendorIdViaContract(String contractId) {
        if (contractId == null || contractId.isBlank()) return null;
        return contractRepository.findById(contractId)
                .map(c -> c.getVendorId())
                .orElse(null);
    }

    private DeliveryResponse toDTO(Delivery delivery) {
        DeliveryResponse dto = new DeliveryResponse();
        dto.setDeliveryId(delivery.getDeliveryId());
        dto.setContractId(delivery.getContractId());
        dto.setDate(delivery.getDate());
        dto.setItem(delivery.getItem());
        dto.setQuantity(delivery.getQuantity());
        dto.setStatus(delivery.getStatus());
        return dto;
    }
}
