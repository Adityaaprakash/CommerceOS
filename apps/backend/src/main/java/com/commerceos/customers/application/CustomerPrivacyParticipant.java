package com.commerceos.customers.application;

import java.time.Instant;
import java.util.UUID;

/**
 * Extension SPI implemented by downstream modules (future Phase 5C..7D participants or test
 * collaborators) to propagate customer DPDP anonymization within or across transactional boundaries.
 */
public interface CustomerPrivacyParticipant {

    enum PropagationStatus {
        COMPLETED,
        DEFERRED
    }

    record PropagationOutcome(String participant, PropagationStatus status, String detail) {}

    String participantName();

    PropagationOutcome onCustomerAnonymized(UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt);
}
