package com.commerceos.platformops.internal.privacy;

import com.commerceos.customers.application.CustomerPrivacyParticipant;
import com.commerceos.orders.application.OrderReadService;
import com.commerceos.platformops.internal.retention.NotificationAndOutboxRetentionService;
import com.commerceos.platformops.internal.retention.NotificationAndOutboxRetentionService.PrivacyRedactionCounts;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Integrates notification and outbox PII redaction into DPDP customer erasure before
 * {@code OrderCustomerPrivacyParticipant} clears {@code orders.customer_id}, preserving
 * financial/deduplication rows while blocking replay and removing erased personal hints/payloads.
 *
 * <p>Global lock order: {@code customers (FOR UPDATE) -> orders (id ASC FOR UPDATE) ->
 * outbox_events (id ASC FOR UPDATE) -> notification_logs (id ASC FOR UPDATE)}.
 */
@Component
@Order(4)
public class NotificationAndOutboxPrivacyParticipant implements CustomerPrivacyParticipant {

    public static final String PARTICIPANT_NAME = "notifications_outbox";

    private final OrderReadService orderReadService;
    private final NotificationAndOutboxRetentionService retentionService;
    private final TenantTransactionExecutor tenantTxExecutor;

    public NotificationAndOutboxPrivacyParticipant(
            OrderReadService orderReadService,
            NotificationAndOutboxRetentionService retentionService,
            TenantTransactionExecutor tenantTxExecutor) {
        this.orderReadService = Objects.requireNonNull(orderReadService, "orderReadService must not be null");
        this.retentionService = Objects.requireNonNull(retentionService, "retentionService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    @Override
    public String participantName() {
        return PARTICIPANT_NAME;
    }

    @Override
    public PropagationOutcome onCustomerAnonymized(
            UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        Instant effectiveTime = occurredAt != null ? occurredAt : orderReadService.dbClockNow(tenantId);
        List<UUID> orderIds = orderReadService.lockOrderIdsForCustomerPrivacy(tenantId, customerId);
        PrivacyRedactionCounts counts =
                retentionService.redactForCustomerPrivacyErasure(tenantId, customerId, orderIds, effectiveTime);
        String detail = "redactedOutboxEvents=" + counts.outboxEventsRedacted() + ",redactedNotificationLogs="
                + counts.notificationLogsRedacted();
        return new PropagationOutcome(PARTICIPANT_NAME, PropagationStatus.COMPLETED, detail);
    }
}
