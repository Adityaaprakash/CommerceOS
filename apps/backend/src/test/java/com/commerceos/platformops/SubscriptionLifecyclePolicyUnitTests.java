package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.platformops.application.BillingInterval;
import com.commerceos.platformops.application.SubscriptionLifecyclePolicy;
import com.commerceos.platformops.application.SubscriptionLifecyclePolicy.TransitionAuthority;
import com.commerceos.platformops.application.SubscriptionLifecyclePolicy.TransitionRequest;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

class SubscriptionLifecyclePolicyUnitTests {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Test
    void rejectsBrowserOrUnverifiedActivationsAndTerminalResurrections() {
        assertThatThrownBy(() -> SubscriptionLifecyclePolicy.assertTransitionAllowed(new TransitionRequest(
                        SubscriptionState.TRIALING,
                        SubscriptionState.ACTIVE,
                        TransitionAuthority.MERCHANT_OWNER,
                        false)))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);

        assertThatThrownBy(() -> SubscriptionLifecyclePolicy.assertTransitionAllowed(new TransitionRequest(
                        SubscriptionState.PENDING_AUTHORIZATION,
                        SubscriptionState.ACTIVE,
                        TransitionAuthority.VERIFIED_PROVIDER_EVENT,
                        false)))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);

        assertThat(SubscriptionLifecyclePolicy.isTransitionAllowed(
                        SubscriptionState.CANCELLED, SubscriptionState.ACTIVE))
                .isFalse();
        assertThat(SubscriptionLifecyclePolicy.isTransitionAllowed(SubscriptionState.EXPIRED, SubscriptionState.ACTIVE))
                .isFalse();
        assertThat(SubscriptionLifecyclePolicy.isTransitionAllowed(
                        SubscriptionState.ACTIVE, SubscriptionState.TRIALING))
                .isFalse();
    }

    @Test
    void permitsVerifiedTransitionsAndComputesAvailableActions() {
        SubscriptionLifecyclePolicy.assertTransitionAllowed(new TransitionRequest(
                SubscriptionState.TRIALING,
                SubscriptionState.ACTIVE,
                TransitionAuthority.VERIFIED_PROVIDER_EVENT,
                true));
        SubscriptionLifecyclePolicy.assertTransitionAllowed(new TransitionRequest(
                SubscriptionState.ACTIVE,
                SubscriptionState.PAST_DUE,
                TransitionAuthority.VERIFIED_PROVIDER_EVENT,
                false));
        SubscriptionLifecyclePolicy.assertTransitionAllowed(new TransitionRequest(
                SubscriptionState.PAST_DUE, SubscriptionState.ACTIVE, TransitionAuthority.RECONCILIATION_JOB, true));
        SubscriptionLifecyclePolicy.assertTransitionAllowed(new TransitionRequest(
                SubscriptionState.ACTIVE, SubscriptionState.CANCELLED, TransitionAuthority.MERCHANT_OWNER, false));
        SubscriptionLifecyclePolicy.assertTransitionAllowed(new TransitionRequest(
                SubscriptionState.TRIALING, SubscriptionState.EXPIRED, TransitionAuthority.CLOCK_EXPIRY, false));

        assertThat(SubscriptionLifecyclePolicy.availableMerchantActions(SubscriptionState.TRIALING, false, false))
                .containsExactly("CONVERT_TO_PAID");
        assertThat(SubscriptionLifecyclePolicy.availableMerchantActions(SubscriptionState.ACTIVE, false, true))
                .containsExactly("AWAIT_AUTHORIZATION");
    }

    @Test
    void handlesTrialExpiryGraceBoundaryCalendarRolloverAndCheckedMinorUnits() {
        Instant base = ZonedDateTime.of(2026, 12, 31, 23, 30, 0, 0, IST).toInstant();
        Instant trialEnd = base.plusSeconds(86_400L * 14);
        assertThat(SubscriptionLifecyclePolicy.isTrialExpired(
                        SubscriptionState.TRIALING, trialEnd, trialEnd.minusSeconds(1)))
                .isFalse();
        assertThat(SubscriptionLifecyclePolicy.isTrialExpired(SubscriptionState.TRIALING, trialEnd, trialEnd))
                .isTrue();

        Instant graceEnd = trialEnd.plusSeconds(86_400L * 7);
        assertThat(SubscriptionLifecyclePolicy.isGraceExpired(
                        SubscriptionState.PAST_DUE, graceEnd, graceEnd.minusMillis(1)))
                .isFalse();
        assertThat(SubscriptionLifecyclePolicy.isGraceExpired(SubscriptionState.PAST_DUE, graceEnd, graceEnd))
                .isTrue();

        Instant nextMonth = SubscriptionLifecyclePolicy.computeNextPeriodEnd(base, BillingInterval.MONTHLY, IST);
        ZonedDateTime nextMonthIst = ZonedDateTime.ofInstant(nextMonth, IST);
        assertThat(nextMonthIst.getYear()).isEqualTo(2027);
        assertThat(nextMonthIst.getMonthValue()).isEqualTo(1);
        assertThat(nextMonthIst.getDayOfMonth()).isEqualTo(31);

        Instant nextYear = SubscriptionLifecyclePolicy.computeNextPeriodEnd(base, BillingInterval.ANNUAL, IST);
        assertThat(ZonedDateTime.ofInstant(nextYear, IST).getYear()).isEqualTo(2027);

        assertThat(SubscriptionLifecyclePolicy.checkedLineTotalPaise(149_900L, 12))
                .isEqualTo(1_798_800L);
        assertThat(SubscriptionLifecyclePolicy.checkedAddPaise(149_900L, 26_982L))
                .isEqualTo(176_882L);
        assertThatThrownBy(() -> SubscriptionLifecyclePolicy.checkedLineTotalPaise(Long.MAX_VALUE, 2))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> SubscriptionLifecyclePolicy.checkedAddPaise(Long.MAX_VALUE, 1L))
                .isInstanceOf(ArithmeticException.class);
    }
}
