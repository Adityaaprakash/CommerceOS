package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingCredentialsPayload;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.domain.ShiprocketStatusPolicy;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.fulfilment.internal.config.ShippingStartupValidator;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService.EnvelopeCiphertext;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService.WebhookSecretsBundle;
import com.commerceos.fulfilment.internal.security.ShippingMasterKeyProvider;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure unit tests for shipping envelope AES-GCM AAD domain separation, credential validation/masking,
 * and fail-closed startup configuration enforcement.
 */
class ShippingInfrastructureUnitTests {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    @Test
    void envelopeEncryptionBindsTenantConnectionVersionAndModeInAad() {
        String rawKek = randomAesKey();
        ShippingProperties props = defaultProps("kek-v1", rawKek, Map.of(), false, false);
        MockEnvironment env = new MockEnvironment().withProperty("commerceos.shipping.active-kek-id", "kek-v1");
        ShippingEnvelopeCryptoService crypto =
                new ShippingEnvelopeCryptoService(new ShippingMasterKeyProvider(props, env), new JsonMapper());

        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID connId = UUID.randomUUID();
        String webhookSec = "whsec-" + UUID.randomUUID();
        String apiPass = "pass-" + UUID.randomUUID();

        EnvelopeCiphertext creds = crypto.encryptCredentials(
                tenantA,
                connId,
                1L,
                ShippingMode.LIVE,
                new ShippingCredentialsPayload("ops@kitroom.in", apiPass, webhookSec));
        EnvelopeCiphertext wh = crypto.encryptWebhookSecret(tenantA, connId, 2L, ShippingMode.LIVE, webhookSec);

        assertThat(creds.ciphertext()).startsWith("env:v1:kek-v1:");
        assertThat(creds.ciphertext()).doesNotContain("ops@kitroom.in").doesNotContain(apiPass);

        ShippingCredentialsPayload decrypted = crypto.decryptCredentials(
                tenantA, connId, 1L, 2L, ShippingMode.LIVE, creds.ciphertext(), wh.ciphertext());
        assertThat(decrypted.apiEmail()).isEqualTo("ops@kitroom.in");
        assertThat(decrypted.apiPassword()).isEqualTo(apiPass);
        assertThat(decrypted.webhookSecret()).isEqualTo(webhookSec);
        assertThat(decrypted.toString()).doesNotContain(apiPass).doesNotContain(webhookSec);

        WebhookSecretsBundle bundle =
                crypto.decryptWebhookSecrets(tenantA, connId, ShippingMode.LIVE, wh.ciphertext(), 2L, null, null);
        assertThat(bundle.active()).isNotNull();
        assertThat(bundle.active().secret()).isEqualTo(webhookSec);

        assertThatThrownBy(() -> crypto.decryptCredentials(
                        tenantB, connId, 1L, 2L, ShippingMode.LIVE, creds.ciphertext(), wh.ciphertext()))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> crypto.decryptCredentials(
                        tenantA, UUID.randomUUID(), 1L, 2L, ShippingMode.LIVE, creds.ciphertext(), wh.ciphertext()))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> crypto.decryptCredentials(
                        tenantA, connId, 99L, 2L, ShippingMode.LIVE, creds.ciphertext(), wh.ciphertext()))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> crypto.decryptCredentials(
                        tenantA, connId, 1L, 2L, ShippingMode.TEST, creds.ciphertext(), wh.ciphertext()))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void inputValidationAndMaskingEnforceCleanBoundaries() {
        assertThat(ShippingConnection.maskEmail("Alice.Fulfilment@Kitroom.in")).isEqualTo("al****@kitroom.in");
        assertThat(ShippingConnection.maskEmail("a@kitroom.in")).isEqualTo("a****@kitroom.in");

        assertThatThrownBy(() -> ShippingConnection.validateInputCredentials(
                        ShippingProvider.SHIPROCKET,
                        ShippingMode.TEST,
                        "acct_1",
                        "Primary",
                        "not-an-email",
                        "short",
                        "tiny"))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.VALIDATION_FAILED));
    }

    @Test
    void startupValidatorFailsClosedInProdWhenInsecureOverridesOrMissingKek() {
        String validKek = randomAesKey();

        ShippingProperties fakeInProd = defaultProps("kek-v1", validKek, Map.of(), true, false);
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        assertThatThrownBy(() -> new ShippingStartupValidator(fakeInProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fake");

        ShippingProperties customBaseInProd = defaultProps("kek-v1", validKek, Map.of(), false, true);
        assertThatThrownBy(() -> new ShippingStartupValidator(customBaseInProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Custom Shiprocket base URL");

        ShippingProperties missingKekInProd = defaultProps("kek-v1", "", Map.of(), false, false);
        assertThatThrownBy(() -> new ShippingStartupValidator(missingKekInProd, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("master-encryption-key");

        ShippingProperties validProd = defaultProps("kek-v1", validKek, Map.of(), false, false);
        new ShippingStartupValidator(validProd, prodEnv).afterPropertiesSet();
    }

    @Test
    void shiprocketStatusMappingEnforcesMonotonicNonRegressionAndCriticalApiConfirmation() {
        var deliv = ShiprocketStatusPolicy.resolveStatus(38, "Delivered");
        assertThat(deliv.targetState()).isEqualTo(ShipmentState.DELIVERED);
        assertThat(deliv.criticalApiConfirmationRequired()).isTrue();

        var rtoInit = ShiprocketStatusPolicy.resolveStatus(17, "RTO Initiated");
        assertThat(rtoInit.targetState()).isEqualTo(ShipmentState.RTO);
        assertThat(rtoInit.criticalApiConfirmationRequired()).isTrue();

        var rtoDeliv = ShiprocketStatusPolicy.resolveStatus(42, "RTO Delivered");
        assertThat(rtoDeliv.targetState()).isEqualTo(ShipmentState.RETURNED_TO_ORIGIN);
        assertThat(rtoDeliv.criticalApiConfirmationRequired()).isTrue();

        assertThat(ShiprocketStatusPolicy.resolveStatus(40, "Undelivered").targetState())
                .isEqualTo(ShipmentState.DELIVERY_EXCEPTION);
        assertThat(ShiprocketStatusPolicy.resolveStatus(45, "Lost").targetState())
                .isEqualTo(ShipmentState.DELIVERY_EXCEPTION);
        assertThat(ShiprocketStatusPolicy.resolveStatus(6, "Shipped").targetState())
                .isEqualTo(ShipmentState.SHIPPED);
        assertThat(ShiprocketStatusPolicy.resolveStatus(43, "Canceled").externalCancelled())
                .isTrue();

        // Must never skip dispatch or regress terminal states.
        assertThat(ShiprocketStatusPolicy.shouldApplyTransition(ShipmentState.DRAFT, ShipmentState.DELIVERED))
                .isFalse();
        assertThat(ShiprocketStatusPolicy.shouldApplyTransition(ShipmentState.PACKED, ShipmentState.DELIVERED))
                .isFalse();
        assertThat(ShiprocketStatusPolicy.shouldApplyTransition(ShipmentState.DELIVERED, ShipmentState.SHIPPED))
                .isFalse();
        assertThat(ShiprocketStatusPolicy.shouldApplyTransition(
                        ShipmentState.RETURNED_TO_ORIGIN, ShipmentState.DELIVERED))
                .isFalse();
        assertThat(ShiprocketStatusPolicy.shouldApplyTransition(ShipmentState.SHIPPED, ShipmentState.DELIVERED))
                .isTrue();
    }

    private static ShippingProperties defaultProps(
            String kekId, String kek, Map<String, String> prev, boolean fakeEnabled, boolean customBaseUrl) {
        return new ShippingProperties(
                kekId,
                kek,
                prev,
                fakeEnabled,
                new ShippingProperties.RateLimitConfig(Duration.ofMinutes(1), 60, OutagePolicy.FAIL_CLOSED),
                new ShippingProperties.ShiprocketConfig(
                        "https://apiv2.shiprocket.in",
                        customBaseUrl,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(10),
                        Duration.ofHours(230),
                        Duration.ofHours(1),
                        Duration.ofSeconds(60),
                        5),
                new ShippingProperties.WebhookConfig(262_144, Duration.ofHours(24), 8, Duration.ofMinutes(2)),
                new ShippingProperties.ReconciliationConfig(true, 300_000L, 50, 25, Duration.ofMinutes(2), 8));
    }

    private static String randomAesKey() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
