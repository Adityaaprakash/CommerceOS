package com.commerceos.shared.ratelimit;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.UUID;

/**
 * Reusable tenant-scoped, fail-safe fixed-window rate limiter boundary for public endpoints.
 */
public interface PublicRateLimiter {

    enum OutagePolicy {
        FAIL_CLOSED,
        LOCAL_FALLBACK
    }

    void checkTenantIpLimit(
            String scope,
            UUID tenantId,
            HttpServletRequest request,
            int maxRequests,
            Duration window,
            OutagePolicy outagePolicy);
}
