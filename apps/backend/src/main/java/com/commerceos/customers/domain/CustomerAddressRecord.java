package com.commerceos.customers.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Tenant- and customer-owned saved delivery address record.
 */
public record CustomerAddressRecord(
        UUID id,
        UUID tenantId,
        UUID customerId,
        String recipientName,
        String phone,
        String line1,
        String line2,
        String city,
        String stateCode,
        String postalCode,
        String country,
        boolean defaultFlag,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    @Override
    public String toString() {
        return "CustomerAddressRecord[id=" + id + ", tenantId=" + tenantId + ", customerId="
                + customerId + ", stateCode=" + stateCode + ", postalCode=" + postalCode
                + ", defaultFlag=" + defaultFlag + ", version=" + version + "]";
    }
}
