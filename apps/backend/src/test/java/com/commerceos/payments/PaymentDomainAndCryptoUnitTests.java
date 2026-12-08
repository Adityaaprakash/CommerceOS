package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.PaymentReceiptPolicy;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.config.PaymentStartupValidator;
import com.commerceos.payments.internal.security.EnvMasterKeyProvider;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

class PaymentDomainAndCryptoUnitTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void envelopeCryptoEnforcesRandomnessIntegrityAadBindingKekRotationAndFailClosed() {
        String oldKek = IsolationTestSupport.randomSecretBase64();
        String activeKek = IsolationTestSupport.randomSecretBase64();

        PaymentProperties v1Props = new PaymentProperties(
                "kek-v1",
                oldKek,
                Map.of(),
                false,
                Duration.ofSeconds(60),
                Duration.ofMinutes(15),
                Duration.ofSeconds(60),
                5,
                new PaymentProperties.RateLimitConfig(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED),
                new PaymentProperties.RazorpayConfig(
                        "https://api.razorpay.com", false, Duration.ofSeconds(5), Duration.ofSeconds(10)),
                null,
                null);
        PaymentEnvelopeCryptoService v1Crypto =
                new PaymentEnvelopeCryptoService(new EnvMasterKeyProvider(v1Props), objectMapper);

        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID connId = UUID.randomUUID();
        PaymentCredentialsPayload payload = new PaymentCredentialsPayload(
                "rzp_test_Key12345", "super_secret_key_material_99", "whsec_secret_887766");

        assertThat(payload.toString())
                .doesNotContain("super_secret_key_material_99")
                .doesNotContain("whsec_secret_887766");
        var req = new ConfigurePaymentConnectionRequest(
                PaymentProvider.RAZORPAY,
                PaymentMode.TEST,
                "acc_test_1",
                "rzp_test_Key12345",
                "super_secret_key_material_99",
                "whsec_secret_887766");
        assertThat(req.toString())
                .doesNotContain("super_secret_key_material_99")
                .doesNotContain("whsec_secret_887766");

        var env1 = v1Crypto.encryptCredentials(tenantA, connId, 1L, PaymentMode.TEST, payload);
        var env2 = v1Crypto.encryptCredentials(tenantA, connId, 1L, PaymentMode.TEST, payload);
        var whEnv = v1Crypto.encryptWebhookSecret(tenantA, connId, 1L, PaymentMode.TEST, payload.webhookSecret());

        assertThat(env1.ciphertext()).isNotEqualTo(env2.ciphertext());
        assertThat(env1.ciphertext()).doesNotContain("super_secret_key_material_99");
        assertThat(env1.encryptionKeyId()).isEqualTo("kek-v1");

        PaymentCredentialsPayload decrypted = v1Crypto.decryptCredentials(
                tenantA, connId, 1L, PaymentMode.TEST, env1.ciphertext(), whEnv.ciphertext());
        assertThat(decrypted.keyId()).isEqualTo("rzp_test_Key12345");
        assertThat(decrypted.keySecret()).isEqualTo("super_secret_key_material_99");
        assertThat(decrypted.webhookSecret()).isEqualTo("whsec_secret_887766");

        // Context AAD binding rejects wrong tenant, connection, credential version, or mode.
        assertThatThrownBy(() -> v1Crypto.decryptCredentials(
                        tenantB, connId, 1L, PaymentMode.TEST, env1.ciphertext(), whEnv.ciphertext()))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> v1Crypto.decryptCredentials(
                        tenantA, UUID.randomUUID(), 1L, PaymentMode.TEST, env1.ciphertext(), whEnv.ciphertext()))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> v1Crypto.decryptCredentials(
                        tenantA, connId, 2L, PaymentMode.TEST, env1.ciphertext(), whEnv.ciphertext()))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> v1Crypto.decryptCredentials(
                        tenantA, connId, 1L, PaymentMode.LIVE, env1.ciphertext(), whEnv.ciphertext()))
                .isInstanceOf(CommerceOsException.class);

        // Ciphertext tampering fails GCM authentication cleanly.
        String tampered = env1.ciphertext().substring(0, env1.ciphertext().length() - 2)
                + (env1.ciphertext().endsWith("AA") ? "BB" : "AA");
        assertThatThrownBy(() -> v1Crypto.decryptCredentials(
                        tenantA, connId, 1L, PaymentMode.TEST, tampered, whEnv.ciphertext()))
                .isInstanceOf(CommerceOsException.class);

        // Rotating active KEK to kek-v2 preserves decryption of kek-v1 records via previousMasterKeys.
        PaymentProperties v2Props = new PaymentProperties(
                "kek-v2",
                activeKek,
                Map.of("kek-v1", oldKek),
                false,
                Duration.ofSeconds(60),
                Duration.ofMinutes(15),
                Duration.ofSeconds(60),
                5,
                new PaymentProperties.RateLimitConfig(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED),
                new PaymentProperties.RazorpayConfig(
                        "https://api.razorpay.com", false, Duration.ofSeconds(5), Duration.ofSeconds(10)),
                null,
                null);
        PaymentEnvelopeCryptoService v2Crypto =
                new PaymentEnvelopeCryptoService(new EnvMasterKeyProvider(v2Props), objectMapper);
        PaymentCredentialsPayload legacyDecrypted = v2Crypto.decryptCredentials(
                tenantA, connId, 1L, PaymentMode.TEST, env1.ciphertext(), whEnv.ciphertext());
        assertThat(legacyDecrypted.keySecret()).isEqualTo("super_secret_key_material_99");

        // Missing master KEK fails closed.
        PaymentProperties emptyProps =
                new PaymentProperties("kek-v1", "", Map.of(), false, null, null, null, 5, null, null, null, null);
        PaymentEnvelopeCryptoService emptyCrypto =
                new PaymentEnvelopeCryptoService(new EnvMasterKeyProvider(emptyProps), objectMapper);
        assertThatThrownBy(() -> emptyCrypto.encryptCredentials(tenantA, connId, 1L, PaymentMode.TEST, payload))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void productionValidatorRejectsFakeAdapterMissingKekAndCustomUrlsAndPoliciesHold() {
        MockEnvironment prodEnv = new MockEnvironment().withProperty("dummy", "1");
        prodEnv.setActiveProfiles("prod", "api");

        PaymentProperties fakeEnabledProps = new PaymentProperties(
                "kek-v1",
                IsolationTestSupport.randomSecretBase64(),
                Map.of(),
                true,
                Duration.ofSeconds(60),
                Duration.ofMinutes(15),
                Duration.ofSeconds(60),
                5,
                new PaymentProperties.RateLimitConfig(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED),
                new PaymentProperties.RazorpayConfig(
                        "https://api.razorpay.com", false, Duration.ofSeconds(5), Duration.ofSeconds(10)),
                null,
                null);
        assertThatThrownBy(() -> new PaymentStartupValidator(fakeEnabledProps, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fake");

        PaymentProperties customUrlProps = new PaymentProperties(
                "kek-v1",
                IsolationTestSupport.randomSecretBase64(),
                Map.of(),
                false,
                Duration.ofSeconds(60),
                Duration.ofMinutes(15),
                Duration.ofSeconds(60),
                5,
                new PaymentProperties.RateLimitConfig(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED),
                new PaymentProperties.RazorpayConfig(
                        "http://localhost:9999", true, Duration.ofSeconds(5), Duration.ofSeconds(10)),
                null,
                null);
        assertThatThrownBy(() -> new PaymentStartupValidator(customUrlProps, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);

        PaymentProperties missingKekProps =
                new PaymentProperties("kek-v1", "", Map.of(), false, null, null, null, 5, null, null, null, null);
        assertThatThrownBy(() -> new PaymentStartupValidator(missingKekProps, prodEnv).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);

        // Mode-key prefix isolation rejects live keys in TEST mode and test keys in LIVE mode.
        assertThatThrownBy(() -> PaymentConnection.validateInputCredentials(
                        PaymentProvider.RAZORPAY,
                        PaymentMode.TEST,
                        "acc_1234",
                        "rzp_live_12345678",
                        "secret_value_1234",
                        null))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> PaymentConnection.validateInputCredentials(
                        PaymentProvider.RAZORPAY,
                        PaymentMode.LIVE,
                        "acc_1234",
                        "rzp_test_12345678",
                        "secret_value_1234",
                        null))
                .isInstanceOf(CommerceOsException.class);

        assertThat(PaymentConnection.maskKeyId("rzp_test_AbCdEf1234")).isEqualTo("rzp_test_****1234");

        // Receipt generation is bounded <= 40 chars and deterministic.
        UUID tid = UUID.randomUUID();
        UUID oid = UUID.randomUUID();
        String r1 = PaymentReceiptPolicy.deriveLocalOperationKey(tid, oid, 1);
        String r2 = PaymentReceiptPolicy.deriveLocalOperationKey(tid, oid, 2);
        assertThat(r1).hasSize(40).startsWith("rcp_").isNotEqualTo(r2);
        assertThat(r1).isEqualTo(PaymentReceiptPolicy.deriveLocalOperationKey(tid, oid, 1));

        // PaymentAttemptState enforces explicit state machine rules.
        assertThat(PaymentAttemptState.CREATED.canTransitionTo(PaymentAttemptState.INITIATING))
                .isTrue();
        assertThat(PaymentAttemptState.INITIATING.canTransitionTo(PaymentAttemptState.PENDING))
                .isTrue();
        assertThat(PaymentAttemptState.PENDING.canTransitionTo(PaymentAttemptState.CAPTURED))
                .isTrue();
        assertThat(PaymentAttemptState.CAPTURED.canTransitionTo(PaymentAttemptState.FAILED))
                .isFalse();
        assertThat(PaymentAttemptState.FAILED.canTransitionTo(PaymentAttemptState.PENDING))
                .isFalse();
    }
}
