package com.commerceos.customers.domain;

import java.util.Locale;
import java.util.UUID;

/**
 * Pure domain policy governing Phase 4D verified guest-order linking prerequisites before Phase 6A
 * attaches persisted order records.
 *
 * <p>Requires matching storefront tenant, active non-anonymized customer, authoritative verified
 * shopper email ownership, normalized email match, and no conflicting existing customer owner.
 */
public final class GuestOrderLinkingPolicy {

    public enum RejectionReason {
        NONE,
        TENANT_MISMATCH,
        CUSTOMER_NOT_ELIGIBLE,
        EMAIL_NOT_VERIFIED,
        GUEST_EMAIL_INVALID,
        EMAIL_MISMATCH,
        EXISTING_CUSTOMER_CONFLICT,
        HISTORICAL_ORDER_EXCLUDED
    }

    public record LinkingEvaluation(boolean eligible, RejectionReason reason) {}

    private GuestOrderLinkingPolicy() {}

    public static LinkingEvaluation evaluate(
            UUID tenantId,
            CustomerRecord customer,
            UUID verifiedIdentityTenantId,
            String verifiedNormalizedEmail,
            boolean emailVerified,
            boolean identityActive,
            String rawGuestOrderEmail,
            UUID existingOrderCustomerId,
            boolean historicalOrderExcluded) {
        if (tenantId == null || !tenantId.equals(verifiedIdentityTenantId)) {
            return new LinkingEvaluation(false, RejectionReason.TENANT_MISMATCH);
        }
        if (!isCustomerEligible(tenantId, customer)) {
            return new LinkingEvaluation(false, RejectionReason.CUSTOMER_NOT_ELIGIBLE);
        }
        if (!isVerifiedIdentityEmail(identityActive, emailVerified, verifiedNormalizedEmail)) {
            return new LinkingEvaluation(false, RejectionReason.EMAIL_NOT_VERIFIED);
        }
        if (rawGuestOrderEmail == null || rawGuestOrderEmail.isBlank()) {
            return new LinkingEvaluation(false, RejectionReason.GUEST_EMAIL_INVALID);
        }
        String normalizedGuest = rawGuestOrderEmail.trim().toLowerCase(Locale.ROOT);
        if (!verifiedNormalizedEmail.equals(normalizedGuest)) {
            return new LinkingEvaluation(false, RejectionReason.EMAIL_MISMATCH);
        }
        if (existingOrderCustomerId != null && !existingOrderCustomerId.equals(customer.id())) {
            return new LinkingEvaluation(false, RejectionReason.EXISTING_CUSTOMER_CONFLICT);
        }
        if (historicalOrderExcluded) {
            return new LinkingEvaluation(false, RejectionReason.HISTORICAL_ORDER_EXCLUDED);
        }
        return new LinkingEvaluation(true, RejectionReason.NONE);
    }

    private static boolean isCustomerEligible(UUID tenantId, CustomerRecord customer) {
        return customer != null
                && tenantId.equals(customer.tenantId())
                && customer.isActive()
                && !customer.isAnonymized();
    }

    private static boolean isVerifiedIdentityEmail(
            boolean identityActive, boolean emailVerified, String verifiedNormalizedEmail) {
        return identityActive && emailVerified && verifiedNormalizedEmail != null && !verifiedNormalizedEmail.isBlank();
    }
}
