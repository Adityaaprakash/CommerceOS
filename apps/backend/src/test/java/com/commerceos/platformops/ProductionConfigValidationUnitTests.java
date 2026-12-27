package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.fulfilment.internal.config.ShippingStartupValidator;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.config.AuthStartupValidator;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.config.PaymentStartupValidator;
import com.commerceos.platformops.internal.notification.NotificationProperties;
import com.commerceos.platformops.internal.notification.NotificationStartupValidator;
import com.commerceos.platformops.internal.storage.ClamAvProperties;
import com.commerceos.platformops.internal.storage.StorageProperties;
import com.commerceos.platformops.internal.storage.StorageStartupValidator;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.config.TenancyStartupValidator;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Verifies production profile fail-closed startup invariants across storage, payments, shipping,
 * notifications, tenancy, and auth without booting containers.
 */
class ProductionConfigValidationUnitTests {

    private static final String VALID_32_BYTE_B64 = Base64.getEncoder().encodeToString(new byte[32]);

    private static MockEnvironment prodEnv() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod", "api");
        return env;
    }

    @Test
    void storageValidatorEnforcesFourDistinctPrivateBucketsAndHttpsEndpoint() {
        MockEnvironment env = prodEnv();
        ClamAvProperties clamAv = new ClamAvProperties("clamav", 3310, 3000, 15000);

        StorageProperties valid = new StorageProperties(
                "https://s3.ap-south-1.amazonaws.com",
                "ap-south-1",
                "a".repeat(16),
                "b".repeat(24),
                "commerceos-quarantine",
                "commerceos-media",
                "commerceos-documents",
                "commerceos-exports",
                false);
        assertThatCode(() -> new StorageStartupValidator(valid, clamAv, env).afterPropertiesSet())
                .doesNotThrowAnyException();

        StorageProperties missingExports = new StorageProperties(
                null,
                "ap-south-1",
                "a".repeat(16),
                "b".repeat(24),
                "commerceos-quarantine",
                "commerceos-media",
                "commerceos-documents",
                "",
                false);
        assertThatThrownBy(() -> new StorageStartupValidator(missingExports, clamAv, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exports-bucket");

        StorageProperties duplicateBuckets = new StorageProperties(
                null,
                "ap-south-1",
                "a".repeat(16),
                "b".repeat(24),
                "commerceos-quarantine",
                "commerceos-media",
                "commerceos-quarantine",
                "commerceos-exports",
                false);
        assertThatThrownBy(() -> new StorageStartupValidator(duplicateBuckets, clamAv, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("distinct");

        StorageProperties insecureEndpoint = new StorageProperties(
                "http://minio:9000",
                "ap-south-1",
                "a".repeat(16),
                "b".repeat(24),
                "commerceos-quarantine",
                "commerceos-media",
                "commerceos-documents",
                "commerceos-exports",
                true);
        assertThatThrownBy(() -> new StorageStartupValidator(insecureEndpoint, clamAv, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("https");
    }

    @Test
    void paymentAndShippingValidatorsBlockFakeAdaptersAndCustomUrlsInProd() {
        MockEnvironment env = prodEnv();
        PaymentProperties fakePayment = new PaymentProperties(
                "kek-v1", VALID_32_BYTE_B64, Map.of(), true, null, null, null, 5, null, null, null, null);
        assertThatThrownBy(() -> new PaymentStartupValidator(fakePayment, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fake payment adapter");

        PaymentProperties customPaymentUrl = new PaymentProperties(
                "kek-v1",
                VALID_32_BYTE_B64,
                Map.of(),
                false,
                null,
                null,
                null,
                5,
                new PaymentProperties.RateLimitConfig(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED),
                new PaymentProperties.RazorpayConfig("https://sandbox.invalid", true, null, null),
                null,
                null);
        assertThatThrownBy(() -> new PaymentStartupValidator(customPaymentUrl, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Custom Razorpay base URL");

        ShippingProperties fakeShipping =
                new ShippingProperties("kek-v1", VALID_32_BYTE_B64, Map.of(), true, null, null, null, null);
        assertThatThrownBy(() -> new ShippingStartupValidator(fakeShipping, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fake shipping adapter");
    }

    @Test
    void notificationTenancyAndAuthValidatorsFailClosedInProd() {
        MockEnvironment env = prodEnv();

        NotificationProperties unverifiedSender = new NotificationProperties(
                VALID_32_BYTE_B64,
                new NotificationProperties.SenderProperties("noreply@commerceos.in", "CommerceOS", false),
                null);
        assertThatThrownBy(() -> new NotificationStartupValidator(unverifiedSender, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verified platform sender");

        NotificationProperties reservedDomain = new NotificationProperties(
                VALID_32_BYTE_B64,
                new NotificationProperties.SenderProperties("noreply@commerceos.example", "CommerceOS", true),
                null);
        assertThatThrownBy(() -> new NotificationStartupValidator(reservedDomain, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reserved");

        TenancyProperties unsafeTenancy = new TenancyProperties(
                "commerceos.in",
                VALID_32_BYTE_B64,
                "c".repeat(36),
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                false,
                List.of(),
                List.of("10.0.0.0/8"),
                true,
                true,
                false,
                List.of(),
                "https://app.commerceos.in",
                Duration.ofHours(72));
        assertThatThrownBy(() -> new TenancyStartupValidator(unsafeTenancy, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("allow-direct-host-resolution");

        AuthProperties insecureCookie = new AuthProperties(
                VALID_32_BYTE_B64,
                VALID_32_BYTE_B64,
                new AuthProperties.CookieProperties(false, "Lax"),
                null,
                null,
                null,
                null,
                null,
                new AuthProperties.TrustedOriginsProperties(
                        List.of("https://app.commerceos.in"),
                        List.of("https://admin.commerceos.in"),
                        List.of("https://store.commerceos.in")));
        assertThatThrownBy(() -> new AuthStartupValidator(insecureCookie, env).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cookie.secure=true");
    }
}
