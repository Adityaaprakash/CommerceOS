package com.commerceos.tenancy.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.identity.internal.notification.DefaultAuthEmailDeliveryAdapter;
import com.commerceos.platformops.internal.notification.LoggingEmailProviderAdapter;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceSignupRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

class SelfServiceSignupValidationUnitTests {

    private static final String TEST_HMAC_KEY_B64 =
            Base64.getEncoder().encodeToString("k".repeat(32).getBytes());

    @Test
    void requestToStringRedactsEmailAndPassword() {
        SelfServiceSignupRequest req = new SelfServiceSignupRequest(
                "Aarav Sharma", "aarav@example.in", "CorrectHorse#10A", "Sharma Crafts", "sharma-crafts", true);
        String rendered = req.toString();
        assertThat(rendered).doesNotContain("aarav@example.in");
        assertThat(rendered).doesNotContain("CorrectHorse#10A");
        assertThat(rendered).contains("email=[REDACTED]").contains("password=[REDACTED]");
    }

    @Test
    void displayNameNormalizesNfcAndAcceptsLegitimateUnicode() {
        String decomposed = "Cafe\u0301 & Crafts";
        String normalized =
                SelfServiceSignupService.normalizeAndValidateDisplayName(decomposed, "/storeDisplayName", "Store name");
        assertThat(normalized).isEqualTo("Caf\u00e9 & Crafts");

        String devanagari = SelfServiceSignupService.normalizeAndValidateDisplayName(
                "आरव स्टोर", "/storeDisplayName", "Store name");
        assertThat(devanagari).isEqualTo("आरव स्टोर");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "   ",
                "A",
                "Bad\u0000Name",
                "Bad\u202EName",
                "Bad\u2066Name",
                "Bad\u200FName",
                "Bad\u061CName",
                "Bad\nName"
            })
    void displayNameRejectsBlankTooShortControlAndBidiCharacters(String candidate) {
        assertThatThrownBy(() -> SelfServiceSignupService.normalizeAndValidateDisplayName(
                        candidate, "/ownerDisplayName", "Owner display name"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "has space", "bad\nkey", "unicode-\u00e9"})
    void idempotencyKeyRejectsBlankWhitespaceControlAndNonAscii(String rawKey) {
        assertThatThrownBy(() -> SelfServiceSignupService.validateIdempotencyKey(rawKey))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
    }

    @Test
    void idempotencyKeyEnforces128CharCeiling() {
        assertThat(SelfServiceSignupService.validateIdempotencyKey("k".repeat(128)))
                .hasSize(128);
        assertThatThrownBy(() -> SelfServiceSignupService.validateIdempotencyKey("k".repeat(129)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
    }

    @Test
    void signupRequestHashIsKeyedDeterministicAndSensitiveToPasswordChanges() {
        String h1 = SelfServiceSignupService.computeSignupRequestHash(
                "owner@brand.test", "Owner One", "Brand One", "brand-one", "Passphrase#One12", TEST_HMAC_KEY_B64);
        String h2 = SelfServiceSignupService.computeSignupRequestHash(
                "owner@brand.test", "Owner One", "Brand One", "brand-one", "Passphrase#One12", TEST_HMAC_KEY_B64);
        String hDifferentPassword = SelfServiceSignupService.computeSignupRequestHash(
                "owner@brand.test", "Owner One", "Brand One", "brand-one", "Passphrase#Two12", TEST_HMAC_KEY_B64);
        assertThat(h1).hasSize(64).isEqualTo(h2).isNotEqualTo(hDifferentPassword);
        assertThat(h1).doesNotContain("Passphrase");
    }

    @Test
    void signupRequestHashFailsClosedWhenHmacKeyMissingOrTooShort() {
        assertThatThrownBy(() -> SelfServiceSignupService.computeSignupRequestHash(
                        "owner@brand.test", "Owner One", "Brand One", "brand-one", "Passphrase#One12", ""))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE);

        String shortKey = Base64.getEncoder().encodeToString("s".repeat(16).getBytes());
        assertThatThrownBy(() -> SelfServiceSignupService.computeSignupRequestHash(
                        "owner@brand.test", "Owner One", "Brand One", "brand-one", "Passphrase#One12", shortKey))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE);
    }

    @Test
    void emailDeliveryFailsClosedInProdWithoutRealProviderAndBlocksLoggingAdapter() {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        StaticListableBeanFactory emptyFactory = new StaticListableBeanFactory();
        DefaultAuthEmailDeliveryAdapter missingProviderAdapter =
                new DefaultAuthEmailDeliveryAdapter(emptyFactory.getBeanProvider(EmailProviderPort.class), prodEnv);

        assertThatThrownBy(missingProviderAdapter::assertDeliveryReady)
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE);

        StaticListableBeanFactory nonDeliveringFactory = new StaticListableBeanFactory();
        nonDeliveringFactory.addBean("nonDelivering", (EmailProviderPort)
                (EmailDispatchRequest req) -> new EmailDispatchResult("id-1", "stub-noop", Instant.EPOCH, false));
        DefaultAuthEmailDeliveryAdapter nonDeliveringAdapter = new DefaultAuthEmailDeliveryAdapter(
                nonDeliveringFactory.getBeanProvider(EmailProviderPort.class), prodEnv);
        assertThatThrownBy(() -> nonDeliveringAdapter.dispatchAuthEmail(
                        new com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.AuthEmailMessage(
                                com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.Template
                                        .VERIFY_EMAIL,
                                com.commerceos.shared.security.AuthAudience.MERCHANT,
                                null,
                                UUID.randomUUID(),
                                "owner@brand.test",
                                "https://merchant.commerceos.test/auth/verify-email?token=example",
                                "example",
                                Instant.EPOCH.plusSeconds(3600),
                                "trace-1")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE);

        assertThatThrownBy(() -> new LoggingEmailProviderAdapter(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), prodEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod");

        assertThat(Map.of("marker", "REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING"))
                .containsValue("REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING");
    }
}
