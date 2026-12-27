package com.commerceos.platformops.internal.storage;

import java.net.URI;
import java.util.Arrays;
import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Validates S3-compatible object storage and ClamAV configuration at startup and fails closed
 * in {@code prod} if required credentials, buckets, HTTPS endpoints, or scanner hosts are missing.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({StorageProperties.class, ClamAvProperties.class})
public class StorageStartupValidator implements InitializingBean {

    private final StorageProperties storageProperties;
    private final ClamAvProperties clamAvProperties;
    private final Environment environment;

    public StorageStartupValidator(
            StorageProperties storageProperties, ClamAvProperties clamAvProperties, Environment environment) {
        this.storageProperties = Objects.requireNonNull(storageProperties, "storageProperties must not be null");
        this.clamAvProperties = Objects.requireNonNull(clamAvProperties, "clamAvProperties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        if (!isProdProfileActive()) {
            return;
        }
        requireText(storageProperties.region(), "commerceos.storage.region");
        requireText(storageProperties.quarantineBucket(), "commerceos.storage.quarantine-bucket");
        requireText(storageProperties.mediaBucket(), "commerceos.storage.media-bucket");
        requireText(storageProperties.documentsBucket(), "commerceos.storage.documents-bucket");
        requireText(storageProperties.exportsBucket(), "commerceos.storage.exports-bucket");
        requireDistinctBuckets(
                storageProperties.quarantineBucket(),
                storageProperties.mediaBucket(),
                storageProperties.documentsBucket(),
                storageProperties.exportsBucket());
        requireText(storageProperties.accessKey(), "commerceos.storage.access-key");
        requireText(storageProperties.secretKey(), "commerceos.storage.secret-key");
        requireText(clamAvProperties.host(), "commerceos.clamav.host");
        if (clamAvProperties.resolvedPort() < 1 || clamAvProperties.resolvedPort() > 65535) {
            throw new IllegalStateException("commerceos.clamav.port must be between 1 and 65535");
        }
        if (hasText(storageProperties.endpoint())) {
            URI uri = URI.create(storageProperties.endpoint().trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                throw new IllegalStateException("Production commerceos.storage.endpoint must use https");
            }
        }
    }

    private static void requireDistinctBuckets(String... bucketNames) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String bucket : bucketNames) {
            String normalized = bucket.trim();
            if (!seen.add(normalized)) {
                throw new IllegalStateException(
                        "Production storage buckets (quarantine, media, documents, exports) must be distinct");
            }
        }
    }

    private boolean isProdProfileActive() {
        return Arrays.asList(environment.getActiveProfiles()).contains("prod");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void requireText(String value, String propertyName) {
        if (!hasText(value)) {
            throw new IllegalStateException("Missing required production storage configuration: " + propertyName);
        }
    }
}
