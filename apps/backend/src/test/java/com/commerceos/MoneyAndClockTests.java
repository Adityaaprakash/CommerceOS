package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.shared.money.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

class MoneyAndClockTests {

    @Test
    void moneySupportsZeroCheckedArithmeticAndControlledBigDecimalRounding() {
        assertThat(Money.zeroInr()).isEqualTo(Money.ofMinor(0L, "INR"));
        assertThat(Money.zeroInr().isZero()).isTrue();
        assertThat(Money.inr(299900L).toMajor()).isEqualByComparingTo("2999.00");

        Money normalized = Money.ofMinor(1500L, " inr ");
        assertThat(normalized.currency()).isEqualTo("INR");

        Money halfUp = Money.fromMajor(new BigDecimal("10.005"), "INR");
        Money roundDown = Money.fromMajor(new BigDecimal("10.004"), "INR");
        assertThat(halfUp.amountMinor()).isEqualTo(1001L);
        assertThat(roundDown.amountMinor()).isEqualTo(1000L);

        Money explicitFloor = Money.fromMajor(new BigDecimal("10.009"), "INR", RoundingMode.DOWN);
        assertThat(explicitFloor.amountMinor()).isEqualTo(1000L);

        Money sum = Money.inr(1250L).plus(Money.inr(750L));
        assertThat(sum).isEqualTo(Money.inr(2000L));
        assertThat(sum.minus(Money.inr(500L))).isEqualTo(Money.inr(1500L));
        assertThat(Money.inr(300L).times(4L)).isEqualTo(Money.inr(1200L));
    }

    @Test
    void moneySupportsNegativeDeltasForLedgerRefundsAndEnforcesNonNegativeGuardExplicitly() {
        Money refundDelta = Money.inr(500L).negate();
        assertThat(refundDelta.isNegative()).isTrue();
        assertThat(refundDelta.amountMinor()).isEqualTo(-500L);

        Money negativeFromMajor = Money.fromMajor(new BigDecimal("-10.005"), "INR");
        assertThat(negativeFromMajor.amountMinor()).isEqualTo(-1001L);

        Money.zero(" inr ")
                .requireNonNegative("orderTotal")
                .plus(Money.inr(100L))
                .requireNonNegative("orderTotal");

        assertThatThrownBy(() -> refundDelta.requireNonNegative("orderTotal"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("orderTotal");
    }

    @Test
    void moneyRejectsUnsupportedOrDifferentlyScaledCurrenciesAndArithmeticOverflow() {
        assertThatThrownBy(() -> Money.ofMinor(100L, "USD"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("INR only");
        assertThatThrownBy(() -> Money.fromMajor(new BigDecimal("100"), "JPY"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("INR only");
        assertThatThrownBy(() -> Money.fromMajor(new BigDecimal("1.000"), "KWD"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("INR only");
        assertThatThrownBy(() -> Money.zero("EUR"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("INR only");

        assertThatThrownBy(() -> Money.ofMinor(100L, "IN"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.ofMinor(100L, "USD1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.ofMinor(100L, null))
                .isInstanceOf(NullPointerException.class);

        assertThatThrownBy(() -> Money.inr(Long.MAX_VALUE).plus(Money.inr(1L)))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.inr(Long.MIN_VALUE).minus(Money.inr(1L)))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.inr(Long.MAX_VALUE / 2 + 10L).times(2L))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.inr(Long.MIN_VALUE).negate())
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.fromMajor(new BigDecimal("99999999999999999999"), "INR"))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void utcClockAndFixedClockInjectionAreDeterministic() throws Exception {
        var configClass = Class.forName("com.commerceos.shared.internal.config.ClockConfig");
        var ctor = configClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object config = ctor.newInstance();
        var beanMethod = configClass.getDeclaredMethod("utcClock");
        beanMethod.setAccessible(true);
        Clock utcClock = (Clock) beanMethod.invoke(config);

        assertThat(utcClock.getZone()).isEqualTo(ZoneOffset.UTC);

        Instant fixedNow = Instant.parse("2026-11-29T10:15:30Z");
        Clock fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC);
        assertThat(fixedClock.instant()).isEqualTo(fixedNow);
        assertThat(fixedClock.getZone()).isEqualTo(ZoneOffset.UTC);
    }
}
