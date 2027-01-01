package com.commerceos.platformops.internal.billing;

import com.commerceos.platformops.application.BillingInterval;
import com.commerceos.platformops.application.SubscriptionLifecyclePolicy;
import com.commerceos.platformops.application.SubscriptionState;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * Pure translation and out-of-order safety evaluator converting authenticated Razorpay
 * subscription events and fetched provider snapshots into guarded subscription transitions.
 */
public final class PlatformBillingEventTranslator {

    private PlatformBillingEventTranslator() {}

    public enum Action {
        APPLY_TRANSITION,
        REFRESH_RENEWAL,
        RECORD_MANDATE_AUTHORIZED,
        IGNORE_NOOP,
        RECONCILIATION_REQUIRED
    }

    public record EventObservation(
            String eventType,
            String providerStatus,
            String providerPlanId,
            String providerPaymentId,
            String paymentStatus,
            Instant currentStart,
            Instant currentEnd,
            Instant chargeAt,
            Instant endedAt,
            Instant eventOccurredAt,
            int paidCount,
            boolean hasVerifiedPaymentEvidence) {

        public EventObservation(
                String eventType,
                String providerStatus,
                String providerPlanId,
                String providerPaymentId,
                String paymentStatus,
                Instant currentStart,
                Instant currentEnd,
                Instant endedAt,
                Instant eventOccurredAt,
                int paidCount,
                boolean hasVerifiedPaymentEvidence) {
            this(
                    eventType,
                    providerStatus,
                    providerPlanId,
                    providerPaymentId,
                    paymentStatus,
                    currentStart,
                    currentEnd,
                    null,
                    endedAt,
                    eventOccurredAt,
                    paidCount,
                    hasVerifiedPaymentEvidence);
        }
    }

    public record TranslationDecision(
            Action action,
            SubscriptionState targetState,
            Instant periodStart,
            Instant periodEnd,
            Instant graceEnd,
            Instant cancelledAt,
            Instant expiredAt,
            String reason) {

        static TranslationDecision ignore(String reason) {
            return new TranslationDecision(Action.IGNORE_NOOP, null, null, null, null, null, null, reason);
        }

        static TranslationDecision needsReconciliation(String reason) {
            return new TranslationDecision(Action.RECONCILIATION_REQUIRED, null, null, null, null, null, null, reason);
        }
    }

    public record CurrentSubscriptionSnapshot(
            SubscriptionState state,
            BillingInterval interval,
            Instant periodStart,
            Instant periodEnd,
            Instant lastPaidPeriodStart,
            Instant lastPaidPeriodEnd,
            String lastProviderPaymentId,
            Instant graceEnd,
            Instant lastTransitionAt,
            String expectedProviderPlanId) {}

    public static TranslationDecision evaluate(
            CurrentSubscriptionSnapshot current, EventObservation obs, Instant dbNow) {
        Objects.requireNonNull(current, "current must not be null");
        Objects.requireNonNull(obs, "obs must not be null");
        Objects.requireNonNull(dbNow, "dbNow must not be null");

        if (obs.providerPlanId() != null
                && current.expectedProviderPlanId() != null
                && !current.expectedProviderPlanId().equals(obs.providerPlanId())) {
            return TranslationDecision.needsReconciliation("PROVIDER_PLAN_ID_MISMATCH");
        }
        if (current.state().isTerminal()) {
            return TranslationDecision.ignore("TERMINAL_STATE_NON_RESURRECTABLE");
        }

        return switch (obs.eventType()) {
            case "subscription.authenticated" ->
                new TranslationDecision(
                        Action.RECORD_MANDATE_AUTHORIZED,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        "MANDATE_AUTHORIZED_AWAITING_CHARGE");
            case "subscription.activated", "subscription.charged" -> evaluatePaidOrActive(current, obs, dbNow);
            case "subscription.pending", "subscription.halted" -> evaluatePastDue(current, obs, dbNow);
            case "subscription.paused" -> evaluatePaused(current, obs);
            case "subscription.resumed" -> evaluateResumed(current, obs, dbNow);
            case "subscription.cancelled" -> evaluateCancelled(current, obs, dbNow);
            case "subscription.completed", "subscription.expired" -> evaluateExpired(current, obs, dbNow);
            default -> TranslationDecision.ignore("UNHANDLED_EVENT_TYPE");
        };
    }

    public static boolean isGraceExpired(SubscriptionState state, Instant graceEnd, Instant now) {
        return state == SubscriptionState.PAST_DUE && graceEnd != null && !now.isBefore(graceEnd);
    }

    public static Instant computeBoundedRetryAt(
            int nextFailureCount, int baseRetryHours, int maxRetryHours, Instant now) {
        long hours =
                Math.min(maxRetryHours, (long) baseRetryHours * (1L << Math.min(Math.max(nextFailureCount - 1, 0), 6)));
        return now.plusSeconds(hours * 3_600L);
    }

    public static boolean isPreDebitDue(SubscriptionState state, Instant nextChargeAt, int leadHours, Instant now) {
        if (state != SubscriptionState.ACTIVE || nextChargeAt == null) {
            return false;
        }
        Instant windowStart = nextChargeAt.minusSeconds(Math.max(1, leadHours) * 3_600L);
        return !now.isBefore(windowStart) && now.isBefore(nextChargeAt);
    }

    private static TranslationDecision evaluatePaidOrActive(
            CurrentSubscriptionSnapshot current, EventObservation obs, Instant dbNow) {
        if (!obs.hasVerifiedPaymentEvidence()) {
            return TranslationDecision.needsReconciliation("MISSING_VERIFIED_PAYMENT_EVIDENCE");
        }
        if (isDuplicateRenewal(current, obs)) {
            return TranslationDecision.ignore("DUPLICATE_RENEWAL_IDEMPOTENT");
        }
        Instant nextStart = obs.currentStart() != null ? obs.currentStart() : dbNow;
        Instant nextEnd = obs.currentEnd() != null
                ? obs.currentEnd()
                : SubscriptionLifecyclePolicy.computeNextPeriodEnd(nextStart, current.interval(), ZoneOffset.UTC);

        if (current.state() == SubscriptionState.ACTIVE) {
            if (current.lastPaidPeriodEnd() != null && nextEnd.isBefore(current.lastPaidPeriodEnd())) {
                return TranslationDecision.ignore("OUT_OF_ORDER_OLDER_PERIOD");
            }
            return new TranslationDecision(
                    Action.REFRESH_RENEWAL,
                    SubscriptionState.ACTIVE,
                    nextStart,
                    nextEnd,
                    null,
                    null,
                    null,
                    "SUBSCRIPTION_RENEWED");
        }
        if (!SubscriptionLifecyclePolicy.isTransitionAllowed(current.state(), SubscriptionState.ACTIVE)) {
            return TranslationDecision.needsReconciliation("INVALID_ACTIVATION_FROM_" + current.state());
        }
        return new TranslationDecision(
                Action.APPLY_TRANSITION,
                SubscriptionState.ACTIVE,
                nextStart,
                nextEnd,
                null,
                null,
                null,
                "SUBSCRIPTION_ACTIVATED");
    }

    private static boolean isDuplicateRenewal(CurrentSubscriptionSnapshot current, EventObservation obs) {
        if (obs.providerPaymentId() != null && obs.providerPaymentId().equals(current.lastProviderPaymentId())) {
            return true;
        }
        return current.state() == SubscriptionState.ACTIVE
                && obs.currentEnd() != null
                && current.lastPaidPeriodEnd() != null
                && !obs.currentEnd().isAfter(current.lastPaidPeriodEnd());
    }

    private static TranslationDecision evaluatePastDue(
            CurrentSubscriptionSnapshot current, EventObservation obs, Instant dbNow) {
        if (isStaleAgainstActiveState(current, obs)) {
            return TranslationDecision.ignore("STALE_PAST_DUE_EVENT");
        }
        if (current.state() == SubscriptionState.PAST_DUE) {
            return TranslationDecision.ignore("ALREADY_PAST_DUE");
        }
        if (!SubscriptionLifecyclePolicy.isTransitionAllowed(current.state(), SubscriptionState.PAST_DUE)) {
            return TranslationDecision.ignore("PAST_DUE_IGNORED_FROM_" + current.state());
        }
        Instant graceAnchor =
                current.periodEnd() != null && current.periodEnd().isAfter(dbNow) ? current.periodEnd() : dbNow;
        Instant graceEnd = current.graceEnd() != null
                ? current.graceEnd()
                : graceAnchor.plusSeconds(SubscriptionLifecyclePolicy.DEFAULT_GRACE_DAYS * 86_400L);
        return new TranslationDecision(
                Action.APPLY_TRANSITION,
                SubscriptionState.PAST_DUE,
                current.periodStart(),
                current.periodEnd(),
                graceEnd,
                null,
                null,
                "PROVIDER_"
                        + obs.eventType()
                                .substring(obs.eventType().indexOf('.') + 1)
                                .toUpperCase());
    }

    private static TranslationDecision evaluatePaused(CurrentSubscriptionSnapshot current, EventObservation obs) {
        if (isStaleAgainstActiveState(current, obs)) {
            return TranslationDecision.ignore("STALE_PAUSED_EVENT");
        }
        if (current.state() == SubscriptionState.PAUSED) {
            return TranslationDecision.ignore("ALREADY_PAUSED");
        }
        if (!SubscriptionLifecyclePolicy.isTransitionAllowed(current.state(), SubscriptionState.PAUSED)) {
            return TranslationDecision.ignore("PAUSE_IGNORED_FROM_" + current.state());
        }
        return new TranslationDecision(
                Action.APPLY_TRANSITION,
                SubscriptionState.PAUSED,
                current.periodStart(),
                current.periodEnd(),
                current.graceEnd(),
                null,
                null,
                "SUBSCRIPTION_PAUSED");
    }

    private static TranslationDecision evaluateResumed(
            CurrentSubscriptionSnapshot current, EventObservation obs, Instant dbNow) {
        if (current.state() != SubscriptionState.PAUSED) {
            return TranslationDecision.ignore("RESUME_IGNORED_FROM_" + current.state());
        }
        if (!obs.hasVerifiedPaymentEvidence()
                && (current.lastPaidPeriodEnd() == null
                        || !current.lastPaidPeriodEnd().isAfter(dbNow))) {
            return TranslationDecision.needsReconciliation("RESUME_WITHOUT_PAID_COVERAGE");
        }
        Instant nextStart = obs.currentStart() != null ? obs.currentStart() : current.periodStart();
        Instant nextEnd = obs.currentEnd() != null ? obs.currentEnd() : current.periodEnd();
        return new TranslationDecision(
                Action.APPLY_TRANSITION,
                SubscriptionState.ACTIVE,
                nextStart,
                nextEnd,
                null,
                null,
                null,
                "SUBSCRIPTION_RESUMED");
    }

    private static TranslationDecision evaluateCancelled(
            CurrentSubscriptionSnapshot current, EventObservation obs, Instant dbNow) {
        if (!SubscriptionLifecyclePolicy.isTransitionAllowed(current.state(), SubscriptionState.CANCELLED)) {
            return TranslationDecision.ignore("CANCEL_IGNORED_FROM_" + current.state());
        }
        Instant cancelledAt = obs.endedAt() != null ? obs.endedAt() : dbNow;
        return new TranslationDecision(
                Action.APPLY_TRANSITION,
                SubscriptionState.CANCELLED,
                current.periodStart(),
                current.periodEnd(),
                null,
                cancelledAt,
                null,
                "SUBSCRIPTION_CANCELLED");
    }

    private static TranslationDecision evaluateExpired(
            CurrentSubscriptionSnapshot current, EventObservation obs, Instant dbNow) {
        if (!SubscriptionLifecyclePolicy.isTransitionAllowed(current.state(), SubscriptionState.EXPIRED)) {
            return TranslationDecision.ignore("EXPIRE_IGNORED_FROM_" + current.state());
        }
        Instant expiredAt = obs.endedAt() != null ? obs.endedAt() : dbNow;
        return new TranslationDecision(
                Action.APPLY_TRANSITION,
                SubscriptionState.EXPIRED,
                current.periodStart(),
                current.periodEnd(),
                null,
                null,
                expiredAt,
                "SUBSCRIPTION_"
                        + obs.eventType()
                                .substring(obs.eventType().indexOf('.') + 1)
                                .toUpperCase());
    }

    private static boolean isStaleAgainstActiveState(CurrentSubscriptionSnapshot current, EventObservation obs) {
        if (current.state() != SubscriptionState.ACTIVE || obs.eventOccurredAt() == null) {
            return false;
        }
        if (current.lastPaidPeriodStart() != null && obs.eventOccurredAt().isBefore(current.lastPaidPeriodStart())) {
            return true;
        }
        return current.lastTransitionAt() != null && obs.eventOccurredAt().isBefore(current.lastTransitionAt());
    }
}
