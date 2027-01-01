package com.commerceos.platformops.application;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure authoritative state-transition, billing-period, and exact minor-unit arithmetic policy for
 * CommerceOS SaaS subscriptions. Rejects browser-only activations, unverified renewals, terminal
 * resurrections, and invalid state regressions.
 */
public final class SubscriptionLifecyclePolicy {

    public static final int DEFAULT_GRACE_DAYS = 7;

    public enum TransitionAuthority {
        MERCHANT_OWNER,
        VERIFIED_PROVIDER_EVENT,
        RECONCILIATION_JOB,
        CLOCK_EXPIRY,
        PLATFORM_OPS
    }

    public record TransitionRequest(
            SubscriptionState from,
            SubscriptionState to,
            TransitionAuthority authority,
            boolean hasVerifiedPaymentEvidence) {
        public TransitionRequest {
            Objects.requireNonNull(from, "from state must not be null");
            Objects.requireNonNull(to, "to state must not be null");
            Objects.requireNonNull(authority, "authority must not be null");
        }
    }

    private static final Map<SubscriptionState, Set<SubscriptionState>> ALLOWED_TRANSITIONS = buildAllowedTransitions();

    private SubscriptionLifecyclePolicy() {}

    public static boolean isTransitionAllowed(SubscriptionState from, SubscriptionState to) {
        Objects.requireNonNull(from, "from must not be null");
        Objects.requireNonNull(to, "to must not be null");
        if (from == to) {
            return false;
        }
        return ALLOWED_TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    public static void assertTransitionAllowed(TransitionRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        if (!isTransitionAllowed(request.from(), request.to())) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Subscription transition " + request.from() + " -> " + request.to() + " is not permitted.");
        }
        assertAuthorityForTarget(request.to(), request.authority(), request.hasVerifiedPaymentEvidence());
    }

    private static void assertAuthorityForTarget(
            SubscriptionState target, TransitionAuthority authority, boolean hasVerifiedPaymentEvidence) {
        if (target == SubscriptionState.ACTIVE) {
            assertActiveAuthority(authority, hasVerifiedPaymentEvidence);
        } else if (target == SubscriptionState.PAST_DUE || target == SubscriptionState.PAUSED) {
            assertProviderOrClockAuthority(target, authority);
        } else if (target == SubscriptionState.EXPIRED) {
            assertExpiredAuthority(authority);
        } else if (target == SubscriptionState.CANCELLED) {
            assertCancelledAuthority(authority);
        }
    }

    private static void assertActiveAuthority(TransitionAuthority authority, boolean hasVerifiedPaymentEvidence) {
        boolean trustedSource = authority == TransitionAuthority.VERIFIED_PROVIDER_EVENT
                || authority == TransitionAuthority.RECONCILIATION_JOB;
        if (!trustedSource) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Subscription activation requires verified provider webhook or reconciliation authority.");
        }
        if (!hasVerifiedPaymentEvidence) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Subscription activation requires verified provider payment evidence.");
        }
    }

    private static void assertProviderOrClockAuthority(SubscriptionState target, TransitionAuthority authority) {
        Set<TransitionAuthority> allowed = Set.of(
                TransitionAuthority.VERIFIED_PROVIDER_EVENT,
                TransitionAuthority.RECONCILIATION_JOB,
                TransitionAuthority.CLOCK_EXPIRY);
        if (!allowed.contains(authority)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Transition to " + target + " requires provider, reconciliation, or clock-expiry authority.");
        }
    }

    private static void assertExpiredAuthority(TransitionAuthority authority) {
        Set<TransitionAuthority> allowed = Set.of(
                TransitionAuthority.CLOCK_EXPIRY,
                TransitionAuthority.VERIFIED_PROVIDER_EVENT,
                TransitionAuthority.RECONCILIATION_JOB);
        if (!allowed.contains(authority)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Transition to EXPIRED requires clock expiry or verified provider authority.");
        }
    }

    private static void assertCancelledAuthority(TransitionAuthority authority) {
        Set<TransitionAuthority> allowed = Set.of(
                TransitionAuthority.MERCHANT_OWNER,
                TransitionAuthority.VERIFIED_PROVIDER_EVENT,
                TransitionAuthority.RECONCILIATION_JOB,
                TransitionAuthority.PLATFORM_OPS);
        if (!allowed.contains(authority)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Transition to CANCELLED requires owner, verified provider, reconciliation, or platform authority.");
        }
    }

    public static boolean isTrialExpired(SubscriptionState state, Instant trialEnd, Instant now) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(now, "now must not be null");
        return state == SubscriptionState.TRIALING && trialEnd != null && !now.isBefore(trialEnd);
    }

    public static boolean isGraceExpired(SubscriptionState state, Instant graceEnd, Instant now) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(now, "now must not be null");
        return state == SubscriptionState.PAST_DUE && graceEnd != null && !now.isBefore(graceEnd);
    }

    /**
     * Advances a subscription period safely using the authoritative zone (handles leap years,
     * short months, and calendar-year rollover without hardcoded dates).
     */
    public static Instant computeNextPeriodEnd(Instant periodStart, BillingInterval interval, ZoneId zoneId) {
        Objects.requireNonNull(periodStart, "periodStart must not be null");
        Objects.requireNonNull(interval, "interval must not be null");
        Objects.requireNonNull(zoneId, "zoneId must not be null");
        ZonedDateTime startZdt = ZonedDateTime.ofInstant(periodStart, zoneId);
        return switch (interval) {
            case MONTHLY -> startZdt.plusMonths(1).toInstant();
            case ANNUAL -> startZdt.plusYears(1).toInstant();
        };
    }

    /**
     * Exact minor-unit integer multiplication guarding against silent overflow.
     */
    public static long checkedLineTotalPaise(long unitPricePaise, int quantity) {
        if (unitPricePaise < 0L) {
            throw new IllegalArgumentException("unitPricePaise must be >= 0");
        }
        if (quantity < 1) {
            throw new IllegalArgumentException("quantity must be >= 1");
        }
        return Math.multiplyExact(unitPricePaise, quantity);
    }

    /**
     * Exact minor-unit integer addition guarding against silent overflow.
     */
    public static long checkedAddPaise(long leftPaise, long rightPaise) {
        if (leftPaise < 0L || rightPaise < 0L) {
            throw new IllegalArgumentException("Monetary paise amounts must be >= 0");
        }
        return Math.addExact(leftPaise, rightPaise);
    }

    public static List<String> availableMerchantActions(
            SubscriptionState state, boolean cancelAtPeriodEnd, boolean hasPendingOperation) {
        Objects.requireNonNull(state, "state must not be null");
        List<String> actions = new ArrayList<>();
        if (hasPendingOperation) {
            actions.add("AWAIT_AUTHORIZATION");
            return List.copyOf(actions);
        }
        switch (state) {
            case TRIALING -> actions.add("CONVERT_TO_PAID");
            case PENDING_AUTHORIZATION -> actions.add("COMPLETE_AUTHORIZATION");
            case ACTIVE -> {
                actions.add("CHANGE_PLAN");
                if (!cancelAtPeriodEnd) {
                    actions.add("CANCEL_AT_PERIOD_END");
                }
            }
            case PAST_DUE -> {
                actions.add("RETRY_PAYMENT");
                if (!cancelAtPeriodEnd) {
                    actions.add("CANCEL_IMMEDIATELY");
                }
            }
            case PAUSED -> actions.add("CONTACT_SUPPORT");
            case CANCELLED, EXPIRED -> actions.add("START_SUBSCRIPTION");
        }
        return List.copyOf(actions);
    }

    private static Map<SubscriptionState, Set<SubscriptionState>> buildAllowedTransitions() {
        EnumMap<SubscriptionState, Set<SubscriptionState>> map = new EnumMap<>(SubscriptionState.class);
        map.put(
                SubscriptionState.TRIALING,
                EnumSet.of(
                        SubscriptionState.PENDING_AUTHORIZATION,
                        SubscriptionState.ACTIVE,
                        SubscriptionState.CANCELLED,
                        SubscriptionState.EXPIRED));
        map.put(
                SubscriptionState.PENDING_AUTHORIZATION,
                EnumSet.of(SubscriptionState.ACTIVE, SubscriptionState.CANCELLED, SubscriptionState.EXPIRED));
        map.put(
                SubscriptionState.ACTIVE,
                EnumSet.of(
                        SubscriptionState.PAST_DUE,
                        SubscriptionState.PAUSED,
                        SubscriptionState.CANCELLED,
                        SubscriptionState.EXPIRED));
        map.put(
                SubscriptionState.PAST_DUE,
                EnumSet.of(
                        SubscriptionState.ACTIVE,
                        SubscriptionState.PAUSED,
                        SubscriptionState.CANCELLED,
                        SubscriptionState.EXPIRED));
        map.put(
                SubscriptionState.PAUSED,
                EnumSet.of(SubscriptionState.ACTIVE, SubscriptionState.CANCELLED, SubscriptionState.EXPIRED));
        map.put(SubscriptionState.CANCELLED, EnumSet.noneOf(SubscriptionState.class));
        map.put(SubscriptionState.EXPIRED, EnumSet.noneOf(SubscriptionState.class));
        return map;
    }
}
