package com.commerceos.customers.domain;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * Domain policy governing DPDP privacy request canonical identity hashing, lifecycle transitions,
 * anonymization constants, and covered/deferred export/propagation boundaries.
 */
public final class CustomerPrivacyPolicy {

    public static final String ANONYMIZED_DISPLAY_NAME = "Deleted Customer";
    public static final String EVENT_TYPE_PRIVACY_COMPLETED = "customers.privacy.completed.v1";
    public static final List<String> EXPORT_COVERED_MODULES = List.of(
            "identity",
            "customers",
            "customer_addresses",
            "privacy_requests",
            "coupon_redemptions",
            "carts",
            "checkout_quotes",
            "orders");
    public static final List<String> EXPORT_DEFERRED_MODULES =
            List.of("payments", "fulfilment", "returns", "notifications");

    private CustomerPrivacyPolicy() {}

    public static String computeSubmissionRequestHash(
            UUID customerId,
            PrivacyRequestType type,
            String canonicalDetailsJson,
            Function<String, String> hmacHexSigner) {
        Objects.requireNonNull(hmacHexSigner, "hmacHexSigner must not be null");
        String cid = customerId != null ? customerId.toString() : "null";
        String details = canonicalDetailsJson == null ? "" : canonicalDetailsJson;
        String payload = "privacy-req|" + type.name() + "|c:" + cid.length() + ":" + cid + "|d:" + details.length()
                + ":" + details;
        return hmacHexSigner.apply(payload);
    }

    /**
     * Derives an opaque keyed pseudonymous requester correlation tag solely from {@code (tenantId,
     * customerId)} with zero personal contact inputs so erased emails cannot be dictionary-tested.
     */
    public static String computeRequesterRefHash(
            UUID tenantId, UUID customerId, Function<String, String> hmacHexSigner) {
        Objects.requireNonNull(hmacHexSigner, "hmacHexSigner must not be null");
        String basis = "privacy-ref|t:" + Objects.requireNonNull(tenantId, "tenantId must not be null") + "|c:"
                + (customerId != null ? customerId : "none");
        return hmacHexSigner.apply(basis);
    }

    public static Map<String, Object> safePrivacyAuditMeta(PrivacyRequestRecord record) {
        return Map.of(
                "requestId", record.id().toString(),
                "type", record.type().name(),
                "status", record.status().name(),
                "requesterRefHash", record.requesterRefHash());
    }
}
