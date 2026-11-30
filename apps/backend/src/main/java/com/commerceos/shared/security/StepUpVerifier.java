package com.commerceos.shared.security;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Reusable fail-closed step-up MFA freshness gate for sensitive future operations
 * (refunds, payment/shipping secret edits, domain edits, support grants, exports).
 */
@Component
public class StepUpVerifier {

    public static final Duration DEFAULT_FRESHNESS_WINDOW = Duration.ofMinutes(10);

    private final Clock clock;

    public StepUpVerifier(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public void requireFreshStepUp(AuthenticatedActor actor, AuthAudience requiredAudience) {
        requireFreshStepUp(actor, requiredAudience, DEFAULT_FRESHNESS_WINDOW);
    }

    public void requireFreshStepUp(AuthenticatedActor actor, AuthAudience requiredAudience, Duration freshnessWindow) {
        if (actor == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor.audience() != requiredAudience) {
            throw CommerceOsException.of(ApiErrorCode.AUDIENCE_MISMATCH, "Session audience is not permitted.");
        }
        if (actor.authState() == AuthSessionState.MFA_ENROLL_REQUIRED) {
            throw CommerceOsException.of(ApiErrorCode.MFA_ENROLL_REQUIRED, "MFA enrollment is required.");
        }
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(ApiErrorCode.MFA_VERIFICATION_REQUIRED, "MFA verification is required.");
        }
        if (!actor.hasRecentStepUp(clock.instant(), freshnessWindow)) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_STEP_UP_REQUIRED, "Recent MFA step-up verification is required.");
        }
    }
}
