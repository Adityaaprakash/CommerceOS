package com.commerceos.shared.security;

import java.security.Principal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticated request principal resolved from server-side PostgreSQL session storage.
 */
public record AuthenticatedActor(
        UUID userId,
        AuthAudience audience,
        AuthSessionState authState,
        UUID tenantId,
        UUID sessionId,
        Instant mfaVerifiedAt,
        boolean mfaEnabled)
        implements Principal {

    public AuthenticatedActor {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(audience, "audience must not be null");
        Objects.requireNonNull(authState, "authState must not be null");
        Objects.requireNonNull(sessionId, "sessionId must not be null");
        if (audience == AuthAudience.SHOPPER && tenantId == null) {
            throw new IllegalArgumentException("SHOPPER actor requires tenantId");
        }
        if (audience != AuthAudience.SHOPPER && tenantId != null) {
            throw new IllegalArgumentException(audience + " actor must not bind fixed shopper tenantId");
        }
    }

    @Override
    public String getName() {
        return audience.name() + ":" + userId;
    }

    public boolean isFullyAuthenticated() {
        return authState == AuthSessionState.AUTHENTICATED;
    }

    public boolean hasRecentStepUp(Instant now, java.time.Duration freshnessWindow) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(freshnessWindow, "freshnessWindow must not be null");
        if (!isFullyAuthenticated() || !mfaEnabled || mfaVerifiedAt == null) {
            return false;
        }
        Instant cutoff = mfaVerifiedAt.plus(freshnessWindow);
        return now.isBefore(cutoff);
    }
}
