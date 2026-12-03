package com.commerceos.customers.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Tenant-scoped customer domain record.
 */
public record CustomerRecord(
        UUID id,
        UUID tenantId,
        UUID shopperIdentityId,
        String normalizedEmail,
        String displayName,
        String phone,
        CustomerLifecycleStatus status,
        boolean marketingConsent,
        Instant anonymizedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public boolean isActive() {
        return status == CustomerLifecycleStatus.ACTIVE && anonymizedAt == null;
    }

    public boolean isAnonymized() {
        return status == CustomerLifecycleStatus.ANONYMIZED || anonymizedAt != null;
    }

    @Override
    public String toString() {
        return "CustomerRecord[id=" + id + ", tenantId=" + tenantId + ", shopperIdentityId=" + shopperIdentityId
                + ", status=" + status + ", version=" + version + "]";
    }
}
