package com.commerceos.platformops.internal.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for internal ClamAV malware scanning ({@code clamd} TCP protocol).
 */
@ConfigurationProperties(prefix = "commerceos.clamav")
public record ClamAvProperties(String host, Integer port, Integer connectTimeoutMs, Integer readTimeoutMs) {

    public String resolvedHost() {
        return host == null || host.isBlank() ? "127.0.0.1" : host.trim();
    }

    public int resolvedPort() {
        return port == null ? 3310 : port;
    }

    public int resolvedConnectTimeoutMs() {
        return connectTimeoutMs == null ? 3_000 : connectTimeoutMs;
    }

    public int resolvedReadTimeoutMs() {
        return readTimeoutMs == null ? 15_000 : readTimeoutMs;
    }
}
