package com.commerceos.customers.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Tenant-scoped DPDP privacy request persistence record.
 */
public record PrivacyRequestRecord(
        UUID id,
        UUID tenantId,
        UUID customerId,
        UUID shopperIdentityId,
        String requesterEmail,
        String requesterRefHash,
        PrivacyRequestType type,
        PrivacyRequestStatus status,
        PrivacyVerificationMethod verificationMethod,
        String operationKey,
        String requestHash,
        Map<String, Object> requestedDetails,
        Instant dueAt,
        PrivacyDecision decision,
        String decisionReason,
        String processedBy,
        String exportObjectKey,
        Instant exportExpiresAt,
        Map<String, Object> propagationSummary,
        Instant verifiedAt,
        Instant processingStartedAt,
        Instant completedAt,
        Instant rejectedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    @Override
    public String toString() {
        return "PrivacyRequestRecord[id=" + id + ", tenantId=" + tenantId + ", customerId=" + customerId + ", type="
                + type + ", status=" + status + ", version=" + version + "]";
    }
}
