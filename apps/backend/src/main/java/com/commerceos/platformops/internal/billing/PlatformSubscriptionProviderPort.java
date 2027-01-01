package com.commerceos.platformops.internal.billing;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Isolated platform SaaS subscription provider port (distinct from merchant commerce
 * {@code PaymentProviderPort}). All network operations must execute outside database transactions.
 */
public interface PlatformSubscriptionProviderPort {

    CreateSubscriptionOutcome createSubscription(CreateProviderSubscriptionCommand command);

    FetchSubscriptionOutcome fetchSubscription(String externalSubscriptionId);

    CancelSubscriptionOutcome cancelSubscription(String externalSubscriptionId, boolean cancelAtCycleEnd);

    record CreateProviderSubscriptionCommand(
            UUID operationId,
            UUID tenantId,
            String providerPlanId,
            int totalCount,
            Instant expireBy,
            Map<String, String> notes) {}

    record ProviderSubscriptionSnapshot(
            String externalSubscriptionId,
            String providerPlanId,
            String status,
            String shortUrl,
            Instant currentStart,
            Instant currentEnd,
            Instant chargeAt,
            int paidCount,
            int totalCount,
            int remainingCount) {}

    sealed interface CreateSubscriptionOutcome
            permits CreateSubscriptionOutcome.Created,
                    CreateSubscriptionOutcome.DefinitiveRejection,
                    CreateSubscriptionOutcome.AmbiguousFailure {

        record Created(ProviderSubscriptionSnapshot snapshot) implements CreateSubscriptionOutcome {}

        record DefinitiveRejection(String safeCode, String safeDetail) implements CreateSubscriptionOutcome {}

        record AmbiguousFailure(String uncertaintyReason, String safeCode, String safeDetail)
                implements CreateSubscriptionOutcome {}
    }

    sealed interface FetchSubscriptionOutcome
            permits FetchSubscriptionOutcome.Found,
                    FetchSubscriptionOutcome.NotFound,
                    FetchSubscriptionOutcome.Unavailable {

        record Found(ProviderSubscriptionSnapshot snapshot) implements FetchSubscriptionOutcome {}

        record NotFound(String safeDetail) implements FetchSubscriptionOutcome {}

        record Unavailable(String safeCode, String safeDetail) implements FetchSubscriptionOutcome {}
    }

    sealed interface CancelSubscriptionOutcome
            permits CancelSubscriptionOutcome.Cancelled,
                    CancelSubscriptionOutcome.Rejected,
                    CancelSubscriptionOutcome.Unavailable {

        record Cancelled(ProviderSubscriptionSnapshot snapshot) implements CancelSubscriptionOutcome {}

        record Rejected(String safeCode, String safeDetail) implements CancelSubscriptionOutcome {}

        record Unavailable(String safeCode, String safeDetail) implements CancelSubscriptionOutcome {}
    }
}
