package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityAccount;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityStatus;
import com.commerceos.identity.internal.domain.IdentityPoolModels.SessionRecord;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.MerchantMfaRequirementPort;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

/**
 * Authoritative PostgreSQL-backed opaque session lifecycle service enforcing idle/absolute
 * expiration, MFA state expiration, bounded {@code last_seen_at} updates, and session rotation.
 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SessionService {

    public record IssuedSession(
            AuthenticatedActor actor,
            String rawSessionToken,
            String csrfToken,
            Instant idleExpiresAt,
            Instant absoluteExpiresAt) {}

    private final IdentityJdbcRepository repository;
    private final SessionCookieCodec cookieCodec;
    private final CsrfTokenService csrfTokenService;
    private final AuthProperties properties;
    private final Clock clock;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ObjectProvider<MerchantMfaRequirementPort> merchantMfaRequirementProvider;

    public SessionService(
            IdentityJdbcRepository repository,
            SessionCookieCodec cookieCodec,
            CsrfTokenService csrfTokenService,
            AuthProperties properties,
            Clock clock,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<MerchantMfaRequirementPort> merchantMfaRequirementProvider) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.cookieCodec = Objects.requireNonNull(cookieCodec, "cookieCodec must not be null");
        this.csrfTokenService = Objects.requireNonNull(csrfTokenService, "csrfTokenService must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.merchantMfaRequirementProvider = Objects.requireNonNull(
                merchantMfaRequirementProvider, "merchantMfaRequirementProvider must not be null");
    }

    public IssuedSession createSession(
            IdentityAccount account,
            AuthSessionState initialState,
            Instant mfaVerifiedAt,
            HttpServletResponse response) {
        Instant now = clock.instant();
        UUID sessionId = UUID.randomUUID();
        UUID rotationFamily = UUID.randomUUID();
        String rawToken = TokenDigest.generateOpaqueToken();
        String tokenHash = TokenDigest.sha256Hex(rawToken);
        AuthenticatedActor actor = new AuthenticatedActor(
                account.id(),
                account.audience(),
                initialState,
                account.tenantId(),
                sessionId,
                mfaVerifiedAt,
                account.mfaEnabled());
        String csrfToken = csrfTokenService.issueForSession(actor);
        String csrfHash = TokenDigest.sha256Hex(csrfToken);

        Instant absoluteExpiresAt = now.plus(absoluteTtl(account.audience()));
        Instant idleExpiresAt = computeIdleExpiry(now, account.audience(), initialState, absoluteExpiresAt);

        repository.insertSession(
                account.audience(),
                sessionId,
                account.tenantId(),
                account.id(),
                tokenHash,
                csrfHash,
                initialState,
                mfaVerifiedAt,
                idleExpiresAt,
                absoluteExpiresAt,
                rotationFamily,
                now);

        cookieCodec.writeSessionCookie(
                response, account.audience(), rawToken, Duration.between(now, absoluteExpiresAt));
        cookieCodec.clearPreAuthCsrfCookie(response, account.audience());
        return new IssuedSession(actor, rawToken, csrfToken, idleExpiresAt, absoluteExpiresAt);
    }

    public IssuedSession rotateSession(
            SessionRecord current,
            AuthSessionState nextState,
            Instant mfaVerifiedAt,
            boolean mfaEnabledNow,
            String rotationReason,
            HttpServletResponse response) {
        Instant now = clock.instant();
        UUID newSessionId = UUID.randomUUID();
        String rawToken = TokenDigest.generateOpaqueToken();
        String tokenHash = TokenDigest.sha256Hex(rawToken);
        AuthenticatedActor nextActor = new AuthenticatedActor(
                current.userId(),
                current.audience(),
                nextState,
                current.tenantId(),
                newSessionId,
                mfaVerifiedAt,
                mfaEnabledNow);
        String csrfToken = csrfTokenService.issueForSession(nextActor);
        String csrfHash = TokenDigest.sha256Hex(csrfToken);

        Instant newIdleExpiresAt = computeIdleExpiry(now, current.audience(), nextState, current.absoluteExpiresAt());
        if (!now.isBefore(current.absoluteExpiresAt())) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Session has reached absolute expiry.");
        }

        repository.rotateSessionOrFail(
                current.audience(),
                current.tenantId(),
                current.id(),
                rotationReason,
                newSessionId,
                current.userId(),
                tokenHash,
                csrfHash,
                nextState,
                mfaVerifiedAt,
                newIdleExpiresAt,
                current.absoluteExpiresAt(),
                current.rotationFamily(),
                now);

        Duration remaining = Duration.between(now, current.absoluteExpiresAt());
        cookieCodec.writeSessionCookie(response, current.audience(), rawToken, remaining);
        return new IssuedSession(nextActor, rawToken, csrfToken, newIdleExpiresAt, current.absoluteExpiresAt());
    }

    public Optional<SessionRecord> resolveValidSession(AuthAudience audience, UUID tenantId, String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String tokenHash = TokenDigest.sha256Hex(rawToken);
        if (audience == AuthAudience.SHOPPER) {
            return tenantTxExecutor.executeInTenantTransaction(
                    tenantId, () -> resolveAndTouchSession(audience, tenantId, tokenHash));
        }
        return resolveAndTouchSession(audience, tenantId, tokenHash);
    }

    public SessionRecord requireValidSessionByActor(AuthenticatedActor actor, String rawToken) {
        if (actor == null || rawToken == null || rawToken.isBlank()) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        String tokenHash = TokenDigest.sha256Hex(rawToken);
        if (actor.audience() == AuthAudience.SHOPPER) {
            return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                    actor.tenantId(), () -> findAndValidateActorSession(actor, tokenHash));
        }
        return findAndValidateActorSession(actor, tokenHash);
    }

    private Optional<SessionRecord> resolveAndTouchSession(AuthAudience audience, UUID tenantId, String tokenHash) {
        Optional<SessionRecord> found = repository.findSessionByTokenHash(audience, tenantId, tokenHash);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        SessionRecord session = found.get();
        Instant now = clock.instant();
        if (!isSessionCurrentlyValid(session, now)) {
            return Optional.empty();
        }
        SessionRecord reconciled = reconcileDynamicMfaState(session, true, now);
        refreshLastSeenIfDue(reconciled, now);
        return Optional.of(reconciled);
    }

    private SessionRecord findAndValidateActorSession(AuthenticatedActor actor, String tokenHash) {
        SessionRecord session = repository
                .findSessionByTokenHash(actor.audience(), actor.tenantId(), tokenHash)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Session is invalid or expired."));
        Instant now = clock.instant();
        if (!session.id().equals(actor.sessionId()) || !isSessionCurrentlyValid(session, now)) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Session is invalid or expired.");
        }
        return reconcileDynamicMfaState(session, false, now);
    }

    private SessionRecord reconcileDynamicMfaState(SessionRecord session, boolean persistTransition, Instant now) {
        if (session.audience() != AuthAudience.MERCHANT || session.mfaEnabled()) {
            return session;
        }
        MerchantMfaRequirementPort mfaPort = merchantMfaRequirementProvider.getIfAvailable();
        boolean dynamicRequired = mfaPort != null && mfaPort.requiresMandatoryMfa(session.userId());
        if (!dynamicRequired && !session.mfaMandatory()) {
            return session;
        }
        if (session.authState() == AuthSessionState.AUTHENTICATED) {
            if (persistTransition) {
                repository.updateMerchantSessionAuthState(session.id(), AuthSessionState.MFA_ENROLL_REQUIRED, now);
            }
            return new SessionRecord(
                    session.id(),
                    session.audience(),
                    session.userId(),
                    session.tenantId(),
                    session.tokenHash(),
                    session.csrfTokenHash(),
                    AuthSessionState.MFA_ENROLL_REQUIRED,
                    session.mfaVerifiedAt(),
                    session.lastSeenAt(),
                    session.expiresAt(),
                    session.absoluteExpiresAt(),
                    session.revokedAt(),
                    session.revocationReason(),
                    session.rotationFamily(),
                    session.createdAt(),
                    session.identityStatus(),
                    session.mfaEnabled(),
                    true,
                    session.verifiedAt(),
                    session.normalizedEmail(),
                    session.displayName());
        }
        return session;
    }

    private boolean isSessionCurrentlyValid(SessionRecord session, Instant now) {
        if (session.revokedAt() != null || session.identityStatus() != IdentityStatus.ACTIVE) {
            return false;
        }
        if (!now.isBefore(session.expiresAt()) || !now.isBefore(session.absoluteExpiresAt())) {
            return false;
        }
        if (session.authState() == AuthSessionState.AUTHENTICATED
                && (session.audience() == AuthAudience.PLATFORM || session.mfaMandatory())
                && !session.mfaEnabled()) {
            return false;
        }
        return true;
    }

    private void refreshLastSeenIfDue(SessionRecord session, Instant now) {
        if (session.authState() != AuthSessionState.AUTHENTICATED) {
            return;
        }
        Duration interval = properties.sessions().lastSeenWriteInterval();
        if (now.isBefore(session.lastSeenAt().plus(interval))) {
            return;
        }
        Instant nextIdle = computeIdleExpiry(now, session.audience(), session.authState(), session.absoluteExpiresAt());
        repository.touchLastSeen(session.audience(), session.tenantId(), session.id(), now, nextIdle);
    }

    public Duration stepUpFreshnessWindow() {
        return properties.sessions().stepUpFreshnessWindow();
    }

    private Instant computeIdleExpiry(
            Instant now, AuthAudience audience, AuthSessionState state, Instant absoluteExpiresAt) {
        Duration ttl = state == AuthSessionState.AUTHENTICATED
                ? idleTtl(audience)
                : properties.sessions().mfaChallengeTtl();
        Instant candidate = now.plus(ttl);
        return candidate.isAfter(absoluteExpiresAt) ? absoluteExpiresAt : candidate;
    }

    private Duration idleTtl(AuthAudience audience) {
        AuthProperties.SessionProperties s = properties.sessions();
        return switch (audience) {
            case SHOPPER -> s.shopperIdleTtl();
            case MERCHANT -> s.merchantIdleTtl();
            case PLATFORM -> s.platformIdleTtl();
        };
    }

    private Duration absoluteTtl(AuthAudience audience) {
        AuthProperties.SessionProperties s = properties.sessions();
        return switch (audience) {
            case SHOPPER -> s.shopperAbsoluteTtl();
            case MERCHANT -> s.merchantAbsoluteTtl();
            case PLATFORM -> s.platformAbsoluteTtl();
        };
    }
}
