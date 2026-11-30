package com.commerceos.identity.application;

import com.commerceos.identity.application.AuthDtos.MfaEnrollConfirmResponse;
import com.commerceos.identity.application.AuthDtos.MfaEnrollResponse;
import com.commerceos.identity.application.AuthDtos.MfaStepUpResponse;
import com.commerceos.identity.application.AuthDtos.RecoveryCodesResponse;
import com.commerceos.identity.application.AuthDtos.SessionResponse;
import com.commerceos.identity.internal.audit.IdentityAuditHelper;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityAccount;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityStatus;
import com.commerceos.identity.internal.domain.IdentityPoolModels.MfaFactorRecord;
import com.commerceos.identity.internal.domain.IdentityPoolModels.MfaFactorStatus;
import com.commerceos.identity.internal.domain.IdentityPoolModels.RecoveryCodeEntry;
import com.commerceos.identity.internal.domain.IdentityPoolModels.SessionRecord;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter.Action;
import com.commerceos.identity.internal.security.EmailNormalizer;
import com.commerceos.identity.internal.security.MfaCryptoService;
import com.commerceos.identity.internal.security.SessionCookieCodec;
import com.commerceos.identity.internal.security.SessionService;
import com.commerceos.identity.internal.security.SessionService.IssuedSession;
import com.commerceos.identity.internal.security.TokenDigest;
import com.commerceos.identity.internal.security.TotpService;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.StepUpVerifier;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * TOTP MFA enrollment, challenge verification, replay prevention, recovery code lifecycle, and
 * step-up authentication freshness service for {@link AuthAudience#MERCHANT} and {@link AuthAudience#PLATFORM}.
 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MfaService {

    private final IdentityJdbcRepository repository;
    private final SessionService sessionService;
    private final SessionCookieCodec cookieCodec;
    private final MfaCryptoService cryptoService;
    private final TotpService totpService;
    private final RedisAuthRateLimiter rateLimiter;
    private final IdentityAuditHelper auditHelper;
    private final StepUpVerifier stepUpVerifier;
    private final AuthProperties properties;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public MfaService(
            IdentityJdbcRepository repository,
            SessionService sessionService,
            SessionCookieCodec cookieCodec,
            MfaCryptoService cryptoService,
            TotpService totpService,
            RedisAuthRateLimiter rateLimiter,
            IdentityAuditHelper auditHelper,
            StepUpVerifier stepUpVerifier,
            AuthProperties properties,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.sessionService = Objects.requireNonNull(sessionService, "sessionService must not be null");
        this.cookieCodec = Objects.requireNonNull(cookieCodec, "cookieCodec must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.totpService = Objects.requireNonNull(totpService, "totpService must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.auditHelper = Objects.requireNonNull(auditHelper, "auditHelper must not be null");
        this.stepUpVerifier = Objects.requireNonNull(stepUpVerifier, "stepUpVerifier must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public MfaEnrollResponse initiateEnrollment(AuthenticatedActor actor, HttpServletRequest request) {
        requireMfaEligibleAudience(actor);
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete MFA challenge before enrolling.");
        }
        String rawToken = cookieCodec
                .readSessionToken(request, actor.audience())
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required."));

        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.tokens().mfaEnrollmentTtl());
        byte[] rawSecret = totpService.generateSecretBytes();
        UUID factorId = UUID.randomUUID();
        String encryptedSecret = cryptoService.encrypt(actor.audience(), actor.userId(), factorId, rawSecret);
        String manualSecret = totpService.encodeBase32(rawSecret);

        String accountLabel = txTemplate.execute(status -> {
            SessionRecord session = sessionService.requireValidSessionByActor(actor, rawToken);
            if (session.mfaEnabled()
                    || repository
                            .lockMfaFactor(actor.audience(), actor.userId(), MfaFactorStatus.ACTIVE)
                            .isPresent()) {
                throw CommerceOsException.of(
                        ApiErrorCode.MFA_ALREADY_ENROLLED, "MFA factor is already active on this account.");
            }
            repository.replacePendingMfaFactor(
                    actor.audience(), factorId, actor.userId(), encryptedSecret, expiresAt, now);
            auditHelper.recordInCurrentTx(
                    actor.audience(),
                    null,
                    actor.userId(),
                    "MFA_ENROLL_INITIATED",
                    "auth/mfa/enroll",
                    AuditResult.SUCCESS,
                    Map.of("factorId", factorId.toString()));
            return session.normalizedEmail();
        });

        String provisioningUri = totpService.buildProvisioningUri(accountLabel, rawSecret);
        return new MfaEnrollResponse(
                manualSecret, provisioningUri, properties.totp().issuer(), expiresAt);
    }

    public MfaEnrollConfirmResponse confirmEnrollment(
            AuthenticatedActor actor, String code, HttpServletRequest request, HttpServletResponse response) {
        requireMfaEligibleAudience(actor);
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete active MFA verification challenge.");
        }
        checkMfaRateLimits(Action.MFA_ENROLL_CONFIRM, actor, request);
        String rawToken = requireSessionCookie(actor, request);
        Instant now = clock.instant();

        List<String> plaintextCodes =
                TokenDigest.generateRecoveryCodes(properties.totp().recoveryCodeCount());
        List<RecoveryCodeEntry> hashedEntries = hashRecoveryCodes(plaintextCodes);

        IssuedSession rotated = txTemplate.execute(status -> {
            requireActiveLockedAccount(actor);
            SessionRecord session = sessionService.requireValidSessionByActor(actor, rawToken);
            MfaFactorRecord pending = repository
                    .lockMfaFactor(actor.audience(), actor.userId(), MfaFactorStatus.PENDING)
                    .orElseThrow(() -> CommerceOsException.of(
                            ApiErrorCode.INVALID_MFA_CODE, "No pending MFA enrollment challenge exists."));
            if (pending.expiresAt() == null || !now.isBefore(pending.expiresAt())) {
                auditMfaFailure(actor, "MFA_ENROLL_CONFIRM_FAILURE", "auth/mfa/enroll/confirm", "CHALLENGE_EXPIRED");
                throw CommerceOsException.of(ApiErrorCode.INVALID_MFA_CODE, "MFA enrollment challenge has expired.");
            }
            byte[] secret =
                    cryptoService.decrypt(actor.audience(), actor.userId(), pending.id(), pending.encryptedSecret());
            OptionalLong matchedStep = totpService.verifyCode(secret, code, now, null);
            if (matchedStep.isEmpty()) {
                auditMfaFailure(actor, "MFA_ENROLL_CONFIRM_FAILURE", "auth/mfa/enroll/confirm", "BAD_TOTP_CODE");
                throw CommerceOsException.of(ApiErrorCode.INVALID_MFA_CODE, "Invalid authenticator verification code.");
            }

            repository.activateMfaFactor(
                    actor.audience(), pending.id(), actor.userId(), matchedStep.getAsLong(), hashedEntries, now);
            IssuedSession nextSession = sessionService.rotateSession(
                    session, AuthSessionState.AUTHENTICATED, now, true, "MFA_ENROLLED", response);
            auditHelper.recordInCurrentTx(
                    actor.audience(),
                    null,
                    actor.userId(),
                    "MFA_ENROLLED",
                    "auth/mfa/enroll/confirm",
                    AuditResult.SUCCESS,
                    Map.of("factorId", pending.id().toString()));
            return nextSession;
        });

        return new MfaEnrollConfirmResponse(
                AuthSessionState.AUTHENTICATED, rotated.actor().mfaVerifiedAt(), plaintextCodes, rotated.csrfToken());
    }

    public SessionResponse verifyChallenge(
            AuthenticatedActor actor, String code, HttpServletRequest request, HttpServletResponse response) {
        requireMfaEligibleAudience(actor);
        if (actor.authState() != AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.FORBIDDEN, "MFA challenge verification is only valid in MFA_CHALLENGE state.");
        }
        checkMfaRateLimits(Action.MFA_VERIFY, actor, request);
        String rawToken = requireSessionCookie(actor, request);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            requireActiveLockedAccount(actor);
            SessionRecord session = sessionService.requireValidSessionByActor(actor, rawToken);
            verifyTotpOnActiveFactor(actor, code, now, "MFA_VERIFY_FAILURE", "auth/mfa/verify");
            IssuedSession rotated = sessionService.rotateSession(
                    session, AuthSessionState.AUTHENTICATED, now, true, "MFA_VERIFIED", response);
            auditHelper.recordInCurrentTx(
                    actor.audience(),
                    null,
                    actor.userId(),
                    "MFA_VERIFIED",
                    "auth/mfa/verify",
                    AuditResult.SUCCESS,
                    Map.of("sessionId", rotated.actor().sessionId().toString()));
            return toAuthenticatedSessionResponse(session, rotated, now);
        });
    }

    public MfaStepUpResponse stepUp(
            AuthenticatedActor actor, String code, HttpServletRequest request, HttpServletResponse response) {
        requireMfaEligibleAudience(actor);
        if (actor.authState() == AuthSessionState.MFA_ENROLL_REQUIRED) {
            throw CommerceOsException.of(ApiErrorCode.MFA_ENROLL_REQUIRED, "MFA enrollment is required.");
        }
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete active MFA challenge first.");
        }
        checkMfaRateLimits(Action.MFA_STEP_UP, actor, request);
        String rawToken = requireSessionCookie(actor, request);
        Instant now = clock.instant();

        IssuedSession rotated = txTemplate.execute(status -> {
            requireActiveLockedAccount(actor);
            SessionRecord session = sessionService.requireValidSessionByActor(actor, rawToken);
            verifyTotpOnActiveFactor(actor, code, now, "MFA_STEP_UP_FAILURE", "auth/mfa/step-up");
            IssuedSession nextSession = sessionService.rotateSession(
                    session, AuthSessionState.AUTHENTICATED, now, true, "MFA_STEP_UP", response);
            auditHelper.recordInCurrentTx(
                    actor.audience(),
                    null,
                    actor.userId(),
                    "MFA_STEP_UP",
                    "auth/mfa/step-up",
                    AuditResult.SUCCESS,
                    Map.of("sessionId", nextSession.actor().sessionId().toString()));
            return nextSession;
        });

        Instant stepUpExpiresAt = now.plus(properties.sessions().stepUpFreshnessWindow());
        return new MfaStepUpResponse(now, stepUpExpiresAt, rotated.csrfToken());
    }

    public SessionResponse recoverWithCode(
            AuthenticatedActor actor,
            String rawRecoveryCode,
            HttpServletRequest request,
            HttpServletResponse response) {
        requireMfaEligibleAudience(actor);
        if (actor.authState() != AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.FORBIDDEN, "MFA recovery is only permitted during an active MFA_CHALLENGE.");
        }
        checkMfaRateLimits(Action.MFA_RECOVERY, actor, request);
        String rawToken = requireSessionCookie(actor, request);
        String normalizedHash = TokenDigest.sha256Hex(TokenDigest.normalizeRecoveryCode(rawRecoveryCode));
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            requireActiveLockedAccount(actor);
            SessionRecord session = sessionService.requireValidSessionByActor(actor, rawToken);
            MfaFactorRecord active = repository
                    .lockMfaFactor(actor.audience(), actor.userId(), MfaFactorStatus.ACTIVE)
                    .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.INVALID_MFA_CODE, "MFA factor not found."));

            int matchedIdx = findUnusedRecoveryCodeIndex(active.recoveryCodes(), normalizedHash);
            if (matchedIdx < 0) {
                auditMfaFailure(actor, "MFA_RECOVERY_FAILURE", "auth/mfa/recovery", "INVALID_RECOVERY_CODE");
                throw CommerceOsException.of(ApiErrorCode.INVALID_MFA_CODE, "Invalid recovery code.");
            }

            List<RecoveryCodeEntry> updatedCodes = new ArrayList<>(active.recoveryCodes());
            updatedCodes.set(
                    matchedIdx,
                    new RecoveryCodeEntry(updatedCodes.get(matchedIdx).hash(), now));
            repository.updateRecoveryCodes(actor.audience(), active.id(), updatedCodes, now);

            IssuedSession rotated = sessionService.rotateSession(
                    session, AuthSessionState.AUTHENTICATED, now, true, "MFA_RECOVERY", response);
            auditHelper.recordInCurrentTx(
                    actor.audience(),
                    null,
                    actor.userId(),
                    "MFA_RECOVERY_USED",
                    "auth/mfa/recovery",
                    AuditResult.SUCCESS,
                    Map.of("factorId", active.id().toString()));
            return toAuthenticatedSessionResponse(session, rotated, now);
        });
    }

    public RecoveryCodesResponse regenerateRecoveryCodes(
            AuthenticatedActor actor, HttpServletRequest request, HttpServletResponse response) {
        requireMfaEligibleAudience(actor);
        stepUpVerifier.requireFreshStepUp(
                actor, actor.audience(), properties.sessions().stepUpFreshnessWindow());
        String rawToken = requireSessionCookie(actor, request);
        Instant now = clock.instant();
        List<String> plaintextCodes =
                TokenDigest.generateRecoveryCodes(properties.totp().recoveryCodeCount());
        List<RecoveryCodeEntry> hashedEntries = hashRecoveryCodes(plaintextCodes);

        IssuedSession rotated = txTemplate.execute(status -> {
            requireActiveLockedAccount(actor);
            SessionRecord session = sessionService.requireValidSessionByActor(actor, rawToken);
            MfaFactorRecord active = repository
                    .lockMfaFactor(actor.audience(), actor.userId(), MfaFactorStatus.ACTIVE)
                    .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.FORBIDDEN, "No active MFA factor."));
            repository.updateRecoveryCodes(actor.audience(), active.id(), hashedEntries, now);
            IssuedSession nextSession = sessionService.rotateSession(
                    session,
                    AuthSessionState.AUTHENTICATED,
                    session.mfaVerifiedAt(),
                    true,
                    "MFA_RECOVERY_REGEN",
                    response);
            auditHelper.recordInCurrentTx(
                    actor.audience(),
                    null,
                    actor.userId(),
                    "MFA_RECOVERY_REGENERATED",
                    "auth/mfa/recovery/regenerate",
                    AuditResult.SUCCESS,
                    Map.of("factorId", active.id().toString()));
            return nextSession;
        });

        return new RecoveryCodesResponse(plaintextCodes, rotated.csrfToken());
    }

    private void requireActiveLockedAccount(AuthenticatedActor actor) {
        IdentityAccount account = repository
                .lockById(actor.audience(), null, actor.userId())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Session account is unavailable."));
        if (account.status() != IdentityStatus.ACTIVE) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Session account is inactive.");
        }
    }

    private void verifyTotpOnActiveFactor(
            AuthenticatedActor actor, String code, Instant now, String auditAction, String resource) {
        MfaFactorRecord active = repository
                .lockMfaFactor(actor.audience(), actor.userId(), MfaFactorStatus.ACTIVE)
                .orElseThrow(() -> {
                    auditMfaFailure(actor, auditAction, resource, "FACTOR_MISSING");
                    return CommerceOsException.of(ApiErrorCode.INVALID_MFA_CODE, "MFA factor is unavailable.");
                });
        byte[] secret = cryptoService.decrypt(actor.audience(), actor.userId(), active.id(), active.encryptedSecret());
        OptionalLong matchedStep = totpService.verifyCode(secret, code, now, active.lastVerifiedStep());
        if (matchedStep.isEmpty()) {
            auditMfaFailure(actor, auditAction, resource, "BAD_OR_REPLAYED_TOTP");
            throw CommerceOsException.of(ApiErrorCode.INVALID_MFA_CODE, "Invalid or already used authenticator code.");
        }
        boolean advanced =
                repository.advanceMfaStepAtomically(actor.audience(), active.id(), matchedStep.getAsLong(), now);
        if (!advanced) {
            auditMfaFailure(actor, auditAction, resource, "CONCURRENT_REPLAY");
            throw CommerceOsException.of(ApiErrorCode.INVALID_MFA_CODE, "Authenticator code has already been used.");
        }
    }

    private void checkMfaRateLimits(Action action, AuthenticatedActor actor, HttpServletRequest request) {
        rateLimiter.checkIpLimit(action, actor.audience(), null, request);
        rateLimiter.checkAccountLimit(
                action, actor.audience(), null, actor.userId().toString());
    }

    private void auditMfaFailure(AuthenticatedActor actor, String action, String resource, String reason) {
        auditHelper.recordIndependentFailure(
                actor.audience(),
                null,
                actor.userId(),
                action,
                resource,
                AuditResult.FAILURE,
                Map.of("reason", reason));
    }

    private String requireSessionCookie(AuthenticatedActor actor, HttpServletRequest request) {
        return cookieCodec
                .readSessionToken(request, actor.audience())
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required."));
    }

    private SessionResponse toAuthenticatedSessionResponse(SessionRecord previous, IssuedSession rotated, Instant now) {
        Instant stepUpExpires = now.plus(properties.sessions().stepUpFreshnessWindow());
        return new SessionResponse(
                true,
                rotated.actor().audience(),
                rotated.actor().userId(),
                previous.displayName(),
                EmailNormalizer.mask(previous.normalizedEmail()),
                previous.verifiedAt() != null,
                rotated.actor().authState(),
                true,
                rotated.actor().mfaVerifiedAt(),
                stepUpExpires,
                rotated.idleExpiresAt(),
                rotated.absoluteExpiresAt(),
                rotated.csrfToken());
    }

    private static void requireMfaEligibleAudience(AuthenticatedActor actor) {
        if (actor == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor.audience() == AuthAudience.SHOPPER) {
            throw CommerceOsException.forbidden("MFA is not supported for shopper accounts.");
        }
    }

    private static int findUnusedRecoveryCodeIndex(List<RecoveryCodeEntry> entries, String normalizedHash) {
        for (int i = 0; i < entries.size(); i++) {
            RecoveryCodeEntry entry = entries.get(i);
            if (entry.isUnused() && TokenDigest.constantTimeEquals(entry.hash(), normalizedHash)) {
                return i;
            }
        }
        return -1;
    }

    private static List<RecoveryCodeEntry> hashRecoveryCodes(List<String> plaintextCodes) {
        List<RecoveryCodeEntry> entries = new ArrayList<>(plaintextCodes.size());
        for (String code : plaintextCodes) {
            entries.add(new RecoveryCodeEntry(TokenDigest.sha256Hex(TokenDigest.normalizeRecoveryCode(code)), null));
        }
        return entries;
    }
}
