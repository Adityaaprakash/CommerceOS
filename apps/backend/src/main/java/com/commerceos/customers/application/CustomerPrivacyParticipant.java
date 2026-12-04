package com.commerceos.customers.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Extension SPI implemented by downstream modules (Phase 5B coupon accounting and future
 * Phase 5C..7D participants) to propagate customer DPDP anonymization and scoped personal
 * data exports within transactional boundaries without reverse module dependencies.
 */
public interface CustomerPrivacyParticipant {

    enum PropagationStatus {
        COMPLETED,
        DEFERRED
    }

    record PropagationOutcome(String participant, PropagationStatus status, String detail) {}

    record PrivacyParticipantExportSection(String moduleName, List<Map<String, Object>> records) {}

    String participantName();

    PropagationOutcome onCustomerAnonymized(UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt);

    default Optional<PrivacyParticipantExportSection> exportCustomerData(UUID tenantId, UUID customerId) {
        return Optional.empty();
    }
}
