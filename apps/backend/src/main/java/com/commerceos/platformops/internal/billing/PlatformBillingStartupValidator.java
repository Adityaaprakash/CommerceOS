package com.commerceos.platformops.internal.billing;

import com.commerceos.shared.security.EnvelopeAesGcmCodec;
import java.net.URI;
import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Fails startup closed if isolated platform SaaS billing credentials, environment prefixes,
 * encryption keys, or HTTPS transport rules are invalid. Never references merchant commerce keys.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PlatformBillingProperties.class)
public class PlatformBillingStartupValidator implements InitializingBean {

    private static final String PROD_RAZORPAY_HOST = "api.razorpay.com";

    private final PlatformBillingProperties properties;
    private final Environment springEnv;

    public PlatformBillingStartupValidator(PlatformBillingProperties properties, Environment springEnv) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.springEnv = Objects.requireNonNull(springEnv, "springEnv must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        validateConfiguration(properties, springEnv.acceptsProfiles(Profiles.of("prod")));
    }

    public static void validateConfiguration(PlatformBillingProperties props, boolean isProd) {
        if (!"RAZORPAY".equals(props.provider())) {
            throw new IllegalStateException("Unsupported platform billing provider: " + props.provider());
        }
        if (!"TEST".equals(props.environment()) && !"LIVE".equals(props.environment())) {
            throw new IllegalStateException("commerceos.billing.environment must be TEST or LIVE");
        }
        if (props.initiationLeaseDuration().isZero()
                || props.initiationLeaseDuration().isNegative()) {
            throw new IllegalStateException("commerceos.billing.initiation-lease-duration must be positive");
        }
        if (!props.enabled()) {
            return;
        }
        var rzp = props.razorpay();
        requireNonBlank(rzp.keyId(), "commerceos.billing.razorpay.key-id");
        requireNonBlank(rzp.keySecret(), "commerceos.billing.razorpay.key-secret");
        requireNonBlank(rzp.webhookSecret(), "commerceos.billing.razorpay.webhook-secret");
        validateKeyPrefix(props.environment(), rzp.keyId());
        if (isProd) {
            validateProductionConstraints(props);
        }
        if (props.masterEncryptionKey() != null && !props.masterEncryptionKey().isBlank()) {
            EnvelopeAesGcmCodec.validateAes256Base64Key(
                    props.masterEncryptionKey(), "commerceos.billing.master-encryption-key");
        } else if (isProd) {
            throw new IllegalStateException(
                    "commerceos.billing.master-encryption-key is required in prod when billing is enabled");
        }
    }

    private static void validateProductionConstraints(PlatformBillingProperties props) {
        var rzp = props.razorpay();
        if (rzp.allowCustomBaseUrl()) {
            throw new IllegalStateException("commerceos.billing.razorpay.allow-custom-base-url must be false in prod");
        }
        URI uri = URI.create(rzp.baseUrl());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !PROD_RAZORPAY_HOST.equalsIgnoreCase(uri.getHost())) {
            throw new IllegalStateException(
                    "commerceos.billing.razorpay.base-url must target https://" + PROD_RAZORPAY_HOST + " in prod");
        }
        if (rzp.webhookSecret().trim().length() < 24) {
            throw new IllegalStateException(
                    "commerceos.billing.razorpay.webhook-secret must be at least 24 characters in prod");
        }
    }

    private static void validateKeyPrefix(String environment, String keyId) {
        String trimmed = keyId.trim();
        if ("LIVE".equals(environment) && !trimmed.startsWith("rzp_live_")) {
            throw new IllegalStateException("Platform billing LIVE environment requires rzp_live_ key prefix");
        }
        if ("TEST".equals(environment) && !trimmed.startsWith("rzp_test_")) {
            throw new IllegalStateException("Platform billing TEST environment requires rzp_test_ key prefix");
        }
    }

    private static void requireNonBlank(String value, String propName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required property when billing is enabled: " + propName);
        }
    }
}
