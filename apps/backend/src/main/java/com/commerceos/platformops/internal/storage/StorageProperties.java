package com.commerceos.platformops.internal.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for S3-compatible private object storage (ADR-013).
 */
@ConfigurationProperties(prefix = "commerceos.storage")
public record StorageProperties(
        String endpoint,
        String region,
        String accessKey,
        String secretKey,
        String quarantineBucket,
        String mediaBucket,
        String documentsBucket,
        String exportsBucket,
        Boolean pathStyleAccess) {

    public boolean resolvedPathStyleAccess() {
        if (pathStyleAccess != null) {
            return pathStyleAccess;
        }
        return endpoint != null && !endpoint.isBlank();
    }
}
