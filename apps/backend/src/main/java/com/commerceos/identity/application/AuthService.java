package com.commerceos.identity.application;

import com.commerceos.identity.application.AuthDtos.GenericAcceptedResponse;
import com.commerceos.identity.application.AuthDtos.LoginRequest;
import com.commerceos.identity.application.AuthDtos.PasswordResetRequest;
import com.commerceos.identity.application.AuthDtos.RegisterRequest;
import com.commerceos.identity.application.AuthDtos.SessionResponse;
import com.commerceos.identity.internal.audit.IdentityAuditHelper;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.domain.IdentityPoolModels.ConsumedVerificationToken;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityAccount;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityStatus;
import com.commerceos.identity.internal.domain.IdentityPoolModels.SessionRecord;
import com.commerceos.identity.internal.domain.IdentityPoolModels.TokenPurpose;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.AuthEmailMessage;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.Template;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter.Action;
import com.commerceos.identity.internal.security.AudienceResolver;
import com.commerceos.identity.internal.security.AudienceResolver.ResolvedRequestBoundary;
import com.commerceos.identity.internal.security.CsrfTokenService;
import com.commerceos.identity.internal.security.EmailNormalizer;
import com.commerceos.identity.internal.security.PasswordService;
import com.commerceos.identity.internal.security.SessionCookieCodec;
import com.commerceos.identity.internal.security.SessionService;
import com.commerceos.identity.internal.security.SessionService.IssuedSession;
import com.commerceos.identity.internal.security.TokenDigest;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.MerchantMfaRequirementPort;
import com.commerceos.shared.security.ShopperCartLoginMergePort;
import com.commerceos.shared.security.ShopperCartLoginMergePort.CartMergeSummary;
import com.commerceos.shared.security.ShopperCartLoginMergePort.CartMergeWarning;
import com.commerceos.shared.security.ShopperRegisteredEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Core authentication application service across isolated shopper, merchant, and platform pools.
 * Holds zero database locks while executing Argon2id hashing or external email dispatch.
 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class AuthService {

    private static final String GENERIC_REGISTER_MSG =
            "If registration is eligible, check your email for verification instructions.";
    private static final String GENERIC_RESEND_MSG =
            "If an unverified eligible account exists, verification instructions have been sent.";
    private static final String GENERIC_RESET_MSG =
            "If an eligible account exists for that email, password reset instructions have been sent.";

    private final IdentityJdbcRepository repository;
    private final PasswordService passwordService;
    private final SessionService sessionService;
    private final SessionCookieCodec cookieCodec;
    private final CsrfTokenService csrfTokenService;
    private final AudienceResolver audienceResolver;
    private final RedisAuthRateLimiter rateLimiter;
    private final AuthEmailDeliveryPort emailDelivery;
    private final IdentityAuditHelper auditHelper;
    private final AuthProperties properties;
    private final Clock clock;
    private final TransactionTemplate txTemplate;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ObjectProvider<MerchantMfaRequirementPort> merchantMfaRequirementProvider;
    private final ObjectProvider<ShopperCartLoginMergePort> shopperCartMergeProvider;
    private final ApplicationEventPublisher eventPublisher;

    public AuthService(
            IdentityJdbcRepository repository,
            PasswordService passwordService,
            SessionService sessionService,
            SessionCookieCodec cookieCodec,
            CsrfTokenService csrfTokenService,
            AudienceResolver audienceResolver,
            RedisAuthRateLimiter rateLimiter,
            AuthEmailDeliveryPort emailDelivery,
            IdentityAuditHelper auditHelper,
            AuthProperties properties,
            Clock clock,
            PlatformTransactionManager transactionManager,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<MerchantMfaRequirementPort> merchantMfaRequirementProvider,
            ObjectProvider<ShopperCartLoginMergePort> shopperCartMergeProvider,
            ApplicationEventPublisher eventPublisher) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.passwordService = Objects.requireNonNull(passwordService, "passwordService must not be null");
        this.sessionService = Objects.requireNonNull(sessionService, "sessionService must not be null");
        this.cookieCodec = Objects.requireNonNull(cookieCodec, "cookieCodec must not be null");
        this.csrfTokenService = Objects.requireNonNull(csrfTokenService, "csrfTokenService must not be null");
        this.audienceResolver = Objects.requireNonNull(audienceResolver, "audienceResolver must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.emailDelivery = Objects.requireNonNull(emailDelivery, "emailDelivery must not be null");
        this.auditHelper = Objects.requireNonNull(auditHelper, "auditHelper must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.merchantMfaRequirementProvider = Objects.requireNonNull(
                merchantMfaRequirementProvider, "merchantMfaRequirementProvider must not be null");
        this.shopperCartMergeProvider =
                Objects.requireNonNull(shopperCartMergeProvider, "shopperCartMergeProvider must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
    }

    public AuthDtos.CsrfTokenResponse issueCsrfToken(
            AuthenticatedActor actor,
            ResolvedRequestBoundary boundary,
            HttpServletRequest request,
            HttpServletResponse response) {
        if (actor != null) {
            String token = csrfTokenService.issueForSession(actor);
            return new AuthDtos.CsrfTokenResponse(token, CsrfTokenService.CSRF_HEADER_NAME, actor.audience());
        }
        String preAuthId = cookieCodec
                .readPreAuthCsrfBinding(request, boundary.audience())
                .orElseGet(() -> {
                    String fresh = TokenDigest.generateOpaqueToken();
                    cookieCodec.writePreAuthCsrfCookie(response, boundary.audience(), fresh);
                    return fresh;
                });
        String token = csrfTokenService.issueForPreAuth(boundary.audience(), preAuthId);
        return new AuthDtos.CsrfTokenResponse(token, CsrfTokenService.CSRF_HEADER_NAME, boundary.audience());
    }

    public GenericAcceptedResponse register(
            RegisterRequest request, ResolvedRequestBoundary boundary, HttpServletRequest httpRequest) {
        if (boundary.audience() == AuthAudience.PLATFORM) {
            auditHelper.recordIndependentFailure(
                    AuthAudience.PLATFORM,
                    null,
                    null,
                    "PLATFORM_PUBLIC_REGISTER_DENIED",
                    "auth/register",
                    AuditResult.DENIED,
                    Map.of());
            throw CommerceOsException.forbidden("Public registration is disabled for platform operators.");
        }
        UUID tenantId =
                boundary.tenantContext() != null ? boundary.tenantContext().tenantId() : null;
        rateLimiter.checkIpLimit(Action.REGISTER, boundary.audience(), tenantId, httpRequest);

        String normalizedEmail = EmailNormalizer.normalizeAndValidate(request.email());
        String cleanName = validateDisplayName(request.displayName());
        passwordService.validateNewPassword(boundary.audience(), request.password(), normalizedEmail);

        String passwordHash = passwordService.hash(request.password());
        String rawVerifyToken = TokenDigest.generateOpaqueToken();
        String tokenHash = TokenDigest.sha256Hex(rawVerifyToken);
        UUID userId = UUID.randomUUID();
        UUID tokenId = UUID.randomUUID();
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.tokens().verifyEmailTtl());

        Boolean created = executeInAudienceTx(boundary.audience(), tenantId, () -> {
            boolean inserted = repository.insertIdentity(
                    boundary.audience(), userId, tenantId, normalizedEmail, passwordHash, cleanName, null, false, now);
            if (!inserted) {
                auditHelper.recordInCurrentTx(
                        boundary.audience(),
                        tenantId,
                        null,
                        "USER_REGISTER_DUPLICATE",
                        "auth/register",
                        AuditResult.FAILURE,
                        Map.of("emailMasked", EmailNormalizer.mask(normalizedEmail)));
                return Boolean.FALSE;
            }
            repository.replaceVerificationToken(
                    boundary.audience(),
                    tenantId,
                    userId,
                    normalizedEmail,
                    TokenPurpose.VERIFY_EMAIL,
                    tokenId,
                    tokenHash,
                    expiresAt,
                    now);
            auditHelper.recordInCurrentTx(
                    boundary.audience(),
                    tenantId,
                    userId,
                    "USER_REGISTERED",
                    "auth/register",
                    AuditResult.SUCCESS,
                    Map.of("emailMasked", EmailNormalizer.mask(normalizedEmail)));
            if (boundary.audience() == AuthAudience.SHOPPER) {
                eventPublisher.publishEvent(
                        new ShopperRegisteredEvent(tenantId, userId, normalizedEmail, cleanName, now));
            }
            return Boolean.TRUE;
        });

        if (Boolean.TRUE.equals(created)) {
            dispatchTrustedAuthEmail(
                    Template.VERIFY_EMAIL,
                    boundary,
                    userId,
                    normalizedEmail,
                    rawVerifyToken,
                    "/auth/verify-email",
                    expiresAt);
        }
        return new GenericAcceptedResponse(true, GENERIC_REGISTER_MSG);
    }

    public SessionResponse login(
            LoginRequest request,
            ResolvedRequestBoundary boundary,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId =
                boundary.tenantContext() != null ? boundary.tenantContext().tenantId() : null;
        rateLimiter.checkIpLimit(Action.LOGIN, boundary.audience(), tenantId, httpRequest);
        String normalizedEmail = EmailNormalizer.normalizeAndValidate(request.email());
        rateLimiter.checkAccountLimit(Action.LOGIN, boundary.audience(), tenantId, normalizedEmail);
        passwordService.validateLoginInputBounds(request.password());

        Optional<IdentityAccount> found = executeInAudienceReadOnlyTx(
                boundary.audience(),
                tenantId,
                () -> repository.findByEmail(boundary.audience(), tenantId, normalizedEmail));
        if (found.isEmpty()) {
            passwordService.performEquivalentDummyWork(request.password());
            auditHelper.recordIndependentFailure(
                    boundary.audience(),
                    tenantId,
                    null,
                    "LOGIN_FAILURE",
                    "auth/login",
                    AuditResult.FAILURE,
                    Map.of("reason", "INVALID_CREDENTIALS"));
            throw CommerceOsException.of(ApiErrorCode.INVALID_CREDENTIALS, "Invalid email or password.");
        }

        IdentityAccount account = found.get();
        boolean passwordOk;
        if (account.status() != IdentityStatus.ACTIVE) {
            passwordService.performEquivalentDummyWork(request.password());
            passwordOk = false;
        } else {
            passwordOk = passwordService.matches(request.password(), account.passwordHash());
        }
        if (!passwordOk || account.status() != IdentityStatus.ACTIVE) {
            auditHelper.recordIndependentFailure(
                    boundary.audience(),
                    tenantId,
                    account.id(),
                    "LOGIN_FAILURE",
                    "auth/login",
                    AuditResult.FAILURE,
                    Map.of("reason", account.status() != IdentityStatus.ACTIVE ? "IDENTITY_INACTIVE" : "BAD_PASSWORD"));
            throw CommerceOsException.of(ApiErrorCode.INVALID_CREDENTIALS, "Invalid email or password.");
        }

        if (account.verifiedAt() == null) {
            auditHelper.recordIndependentFailure(
                    boundary.audience(),
                    tenantId,
                    account.id(),
                    "LOGIN_FAILURE",
                    "auth/login",
                    AuditResult.DENIED,
                    Map.of("reason", "EMAIL_UNVERIFIED"));
            throw CommerceOsException.of(
                    ApiErrorCode.EMAIL_VERIFICATION_REQUIRED, "Verify your email address before signing in.");
        }

        String upgradedHash =
                passwordService.needsUpgrade(account.passwordHash()) ? passwordService.hash(request.password()) : null;

        SessionResponse session = completeLockedLogin(account, upgradedHash, httpResponse);
        if (account.audience() == AuthAudience.SHOPPER) {
            ShopperCartLoginMergePort mergePort = shopperCartMergeProvider.getIfAvailable();
            if (mergePort != null) {
                CartMergeSummary mergeSummary = executePostLoginCartMergeSafely(
                        mergePort, account.tenantId(), account.id(), httpRequest, httpResponse);
                return session.withCartMerge(mergeSummary);
            }
        }
        return session;
    }

    private CartMergeSummary executePostLoginCartMergeSafely(
            ShopperCartLoginMergePort mergePort,
            UUID tenantId,
            UUID shopperIdentityId,
            HttpServletRequest request,
            HttpServletResponse response) {
        try {
            return mergePort.mergeGuestCartOnLogin(tenantId, shopperIdentityId, null, request, response);
        } catch (RuntimeException ex) {
            // Post-auth merge runs in its own transaction after login commits so a transient failure
            // never invalidates verified login or silently destroys/revokes the guest cart.
            return new CartMergeSummary(
                    true,
                    false,
                    null,
                    0L,
                    List.of(new CartMergeWarning(
                            "",
                            null,
                            null,
                            "MERGE_RETRY_REQUIRED",
                            0,
                            0,
                            "Your guest cart could not be merged right now and remains preserved.")),
                    false);
        }
    }

    public SessionResponse currentSession(
            AuthenticatedActor actor, ResolvedRequestBoundary boundary, HttpServletRequest request) {
        if (actor == null) {
            return new SessionResponse(
                    false, boundary.audience(), null, null, null, false, null, false, null, null, null, null, null);
        }
        String rawToken =
                cookieCodec.readSessionToken(request, actor.audience()).orElse(null);
        SessionRecord session = sessionService.requireValidSessionByActor(actor, rawToken);
        String csrfToken = csrfTokenService.issueForSession(actor);
        return toSessionResponse(session, csrfToken);
    }

    public void logout(
            AuthenticatedActor actor,
            ResolvedRequestBoundary boundary,
            HttpServletRequest request,
            HttpServletResponse response) {
        cookieCodec.clearSessionCookie(response, boundary.audience());
        cookieCodec.clearPreAuthCsrfCookie(response, boundary.audience());
        if (actor == null) {
            return;
        }
        String rawToken =
                cookieCodec.readSessionToken(request, actor.audience()).orElse(null);
        if (rawToken == null) {
            return;
        }
        Instant now = clock.instant();
        executeInAudienceTxWithoutResult(actor.audience(), actor.tenantId(), () -> {
            boolean revoked =
                    repository.revokeSession(actor.audience(), actor.tenantId(), actor.sessionId(), now, "LOGOUT");
            if (revoked) {
                auditHelper.recordInCurrentTx(
                        actor.audience(),
                        actor.tenantId(),
                        actor.userId(),
                        "LOGOUT",
                        "auth/logout",
                        AuditResult.SUCCESS,
                        Map.of("sessionId", actor.sessionId().toString()));
            }
        });
    }

    public GenericAcceptedResponse verifyEmail(String rawToken, ResolvedRequestBoundary boundary) {
        if (boundary.audience() == AuthAudience.PLATFORM) {
            throw CommerceOsException.forbidden("Email verification is not applicable for platform operators.");
        }
        UUID tenantId =
                boundary.tenantContext() != null ? boundary.tenantContext().tenantId() : null;
        String tokenHash = TokenDigest.sha256Hex(rawToken);
        Instant now = clock.instant();

        executeInAudienceTxWithoutResult(boundary.audience(), tenantId, () -> {
            IdentityAccount locked = lockActiveIdentityForOpenToken(
                    boundary.audience(),
                    tenantId,
                    TokenPurpose.VERIFY_EMAIL,
                    tokenHash,
                    now,
                    "EMAIL_VERIFY_FAILURE",
                    "auth/verify-email",
                    "Verification link is invalid or expired.");
            ConsumedVerificationToken token = consumeOpenTokenOrFail(
                    boundary.audience(),
                    tenantId,
                    locked.id(),
                    TokenPurpose.VERIFY_EMAIL,
                    tokenHash,
                    now,
                    "EMAIL_VERIFY_FAILURE",
                    "auth/verify-email",
                    "Verification link is invalid or expired.");
            repository.markVerified(boundary.audience(), tenantId, token.userId(), now);
            repository.revokeOpenTokens(boundary.audience(), tenantId, token.userId(), TokenPurpose.VERIFY_EMAIL, now);
            auditHelper.recordInCurrentTx(
                    boundary.audience(),
                    tenantId,
                    token.userId(),
                    "EMAIL_VERIFIED",
                    "auth/verify-email",
                    AuditResult.SUCCESS,
                    Map.of());
        });
        return new GenericAcceptedResponse(true, "Email verification succeeded.");
    }

    public GenericAcceptedResponse resendVerification(
            String rawEmail, ResolvedRequestBoundary boundary, HttpServletRequest request) {
        if (boundary.audience() == AuthAudience.PLATFORM) {
            throw CommerceOsException.forbidden("Verification resend is not applicable for platform operators.");
        }
        UUID tenantId =
                boundary.tenantContext() != null ? boundary.tenantContext().tenantId() : null;
        rateLimiter.checkIpLimit(Action.VERIFY_EMAIL_RESEND, boundary.audience(), tenantId, request);
        String normalizedEmail = EmailNormalizer.normalizeAndValidate(rawEmail);
        rateLimiter.checkAccountLimit(Action.VERIFY_EMAIL_RESEND, boundary.audience(), tenantId, normalizedEmail);

        Optional<IdentityAccount> found = executeInAudienceReadOnlyTx(
                boundary.audience(),
                tenantId,
                () -> repository.findByEmail(boundary.audience(), tenantId, normalizedEmail));
        if (found.isPresent()
                && found.get().status() == IdentityStatus.ACTIVE
                && found.get().verifiedAt() == null) {
            IdentityAccount account = found.get();
            String rawToken = TokenDigest.generateOpaqueToken();
            String tokenHash = TokenDigest.sha256Hex(rawToken);
            Instant now = clock.instant();
            Instant expiresAt = now.plus(properties.tokens().verifyEmailTtl());
            Boolean issued = executeInAudienceTx(boundary.audience(), tenantId, () -> {
                Optional<IdentityAccount> lockedOpt = repository.lockById(boundary.audience(), tenantId, account.id());
                if (lockedOpt.isEmpty()
                        || lockedOpt.get().status() != IdentityStatus.ACTIVE
                        || lockedOpt.get().verifiedAt() != null) {
                    return Boolean.FALSE;
                }
                repository.replaceVerificationToken(
                        boundary.audience(),
                        tenantId,
                        account.id(),
                        lockedOpt.get().normalizedEmail(),
                        TokenPurpose.VERIFY_EMAIL,
                        UUID.randomUUID(),
                        tokenHash,
                        expiresAt,
                        now);
                auditHelper.recordInCurrentTx(
                        boundary.audience(),
                        tenantId,
                        account.id(),
                        "EMAIL_VERIFICATION_RESENT",
                        "auth/verify-email/resend",
                        AuditResult.SUCCESS,
                        Map.of());
                return Boolean.TRUE;
            });
            if (Boolean.TRUE.equals(issued)) {
                dispatchTrustedAuthEmail(
                        Template.VERIFY_EMAIL,
                        boundary,
                        account.id(),
                        normalizedEmail,
                        rawToken,
                        "/auth/verify-email",
                        expiresAt);
            }
        }
        return new GenericAcceptedResponse(true, GENERIC_RESEND_MSG);
    }

    public GenericAcceptedResponse requestPasswordReset(
            String rawEmail, ResolvedRequestBoundary boundary, HttpServletRequest request) {
        if (boundary.audience() == AuthAudience.PLATFORM) {
            auditHelper.recordIndependentFailure(
                    AuthAudience.PLATFORM,
                    null,
                    null,
                    "PLATFORM_PASSWORD_RESET_DENIED",
                    "auth/password/reset-request",
                    AuditResult.DENIED,
                    Map.of());
            throw CommerceOsException.forbidden(
                    "Platform operator self-service password reset is disabled; use administrative recovery.");
        }
        UUID tenantId =
                boundary.tenantContext() != null ? boundary.tenantContext().tenantId() : null;
        rateLimiter.checkIpLimit(Action.PASSWORD_RESET_REQUEST, boundary.audience(), tenantId, request);
        String normalizedEmail = EmailNormalizer.normalizeAndValidate(rawEmail);
        rateLimiter.checkAccountLimit(Action.PASSWORD_RESET_REQUEST, boundary.audience(), tenantId, normalizedEmail);

        Optional<IdentityAccount> found = executeInAudienceReadOnlyTx(
                boundary.audience(),
                tenantId,
                () -> repository.findByEmail(boundary.audience(), tenantId, normalizedEmail));
        if (found.isPresent() && found.get().status() == IdentityStatus.ACTIVE) {
            IdentityAccount account = found.get();
            String rawToken = TokenDigest.generateOpaqueToken();
            String tokenHash = TokenDigest.sha256Hex(rawToken);
            Instant now = clock.instant();
            Instant expiresAt = now.plus(properties.tokens().passwordResetTtl());
            Boolean issued = executeInAudienceTx(boundary.audience(), tenantId, () -> {
                Optional<IdentityAccount> lockedOpt = repository.lockById(boundary.audience(), tenantId, account.id());
                if (lockedOpt.isEmpty() || lockedOpt.get().status() != IdentityStatus.ACTIVE) {
                    return Boolean.FALSE;
                }
                repository.replaceVerificationToken(
                        boundary.audience(),
                        tenantId,
                        account.id(),
                        lockedOpt.get().normalizedEmail(),
                        TokenPurpose.RESET_PASSWORD,
                        UUID.randomUUID(),
                        tokenHash,
                        expiresAt,
                        now);
                auditHelper.recordInCurrentTx(
                        boundary.audience(),
                        tenantId,
                        account.id(),
                        "PASSWORD_RESET_REQUESTED",
                        "auth/password/reset-request",
                        AuditResult.SUCCESS,
                        Map.of());
                return Boolean.TRUE;
            });
            if (Boolean.TRUE.equals(issued)) {
                dispatchTrustedAuthEmail(
                        Template.RESET_PASSWORD,
                        boundary,
                        account.id(),
                        normalizedEmail,
                        rawToken,
                        "/auth/password/reset",
                        expiresAt);
            }
        } else {
            // Confirm outbound email readiness even for absent accounts so prod cannot leak existence via 503.
            audienceResolver.requireTrustedOriginForEmailLinks(boundary.audience(), boundary.tenantContext());
        }
        return new GenericAcceptedResponse(true, GENERIC_RESET_MSG);
    }

    public GenericAcceptedResponse resetPassword(
            PasswordResetRequest request,
            ResolvedRequestBoundary boundary,
            HttpServletRequest httpRequest,
            HttpServletResponse response) {
        if (boundary.audience() == AuthAudience.PLATFORM) {
            auditHelper.recordIndependentFailure(
                    AuthAudience.PLATFORM,
                    null,
                    null,
                    "PLATFORM_PASSWORD_RESET_DENIED",
                    "auth/password/reset",
                    AuditResult.DENIED,
                    Map.of());
            throw CommerceOsException.forbidden(
                    "Platform operator self-service password reset is disabled; use administrative recovery.");
        }
        UUID tenantId =
                boundary.tenantContext() != null ? boundary.tenantContext().tenantId() : null;
        rateLimiter.checkIpLimit(Action.PASSWORD_RESET_COMPLETE, boundary.audience(), tenantId, httpRequest);
        passwordService.validateNewPassword(boundary.audience(), request.newPassword(), null);
        String newPasswordHash = passwordService.hash(request.newPassword());
        String tokenHash = TokenDigest.sha256Hex(request.token());
        Instant now = clock.instant();

        executeInAudienceTxWithoutResult(boundary.audience(), tenantId, () -> {
            IdentityAccount locked = lockActiveIdentityForOpenToken(
                    boundary.audience(),
                    tenantId,
                    TokenPurpose.RESET_PASSWORD,
                    tokenHash,
                    now,
                    "PASSWORD_RESET_FAILURE",
                    "auth/password/reset",
                    "Password reset token is invalid or expired.");
            consumeOpenTokenOrFail(
                    boundary.audience(),
                    tenantId,
                    locked.id(),
                    TokenPurpose.RESET_PASSWORD,
                    tokenHash,
                    now,
                    "PASSWORD_RESET_FAILURE",
                    "auth/password/reset",
                    "Password reset token is invalid or expired.");
            passwordService.validateNewPassword(boundary.audience(), request.newPassword(), locked.normalizedEmail());
            repository.updatePasswordAndRevokeSessions(
                    boundary.audience(), tenantId, locked.id(), newPasswordHash, now);
            auditHelper.recordInCurrentTx(
                    boundary.audience(),
                    tenantId,
                    locked.id(),
                    "PASSWORD_RESET_COMPLETED",
                    "auth/password/reset",
                    AuditResult.SUCCESS,
                    Map.of("mfaPreserved", locked.mfaEnabled()));
        });

        cookieCodec.clearSessionCookie(response, boundary.audience());
        cookieCodec.clearPreAuthCsrfCookie(response, boundary.audience());
        return new GenericAcceptedResponse(true, "Password has been reset cleanly.");
    }

    private IdentityAccount lockActiveIdentityForOpenToken(
            AuthAudience audience,
            UUID tenantId,
            TokenPurpose purpose,
            String tokenHash,
            Instant now,
            String auditAction,
            String resource,
            String errorMsg) {
        UUID userId = repository
                .findOpenTokenUserId(audience, tenantId, purpose, tokenHash, now)
                .orElse(null);
        if (userId == null) {
            auditHelper.recordIndependentFailure(
                    audience, tenantId, null, auditAction, resource, AuditResult.FAILURE, Map.of());
            throw CommerceOsException.of(ApiErrorCode.INVALID_OR_EXPIRED_TOKEN, errorMsg);
        }
        // Acquire identity lock before token row write lock to preserve identity -> tokens lock hierarchy.
        IdentityAccount locked = repository.lockById(audience, tenantId, userId).orElse(null);
        if (locked == null || locked.status() != IdentityStatus.ACTIVE) {
            auditHelper.recordIndependentFailure(
                    audience, tenantId, userId, auditAction, resource, AuditResult.FAILURE, Map.of());
            throw CommerceOsException.of(ApiErrorCode.INVALID_OR_EXPIRED_TOKEN, errorMsg);
        }
        return locked;
    }

    private ConsumedVerificationToken consumeOpenTokenOrFail(
            AuthAudience audience,
            UUID tenantId,
            UUID userId,
            TokenPurpose purpose,
            String tokenHash,
            Instant now,
            String auditAction,
            String resource,
            String errorMsg) {
        return repository
                .consumeVerificationTokenAtomically(audience, tenantId, purpose, tokenHash, now)
                .orElseThrow(() -> {
                    auditHelper.recordIndependentFailure(
                            audience, tenantId, userId, auditAction, resource, AuditResult.FAILURE, Map.of());
                    return CommerceOsException.of(ApiErrorCode.INVALID_OR_EXPIRED_TOKEN, errorMsg);
                });
    }

    private SessionResponse completeLockedLogin(
            IdentityAccount preVerified, String upgradedHash, HttpServletResponse response) {
        Instant now = clock.instant();
        return executeInAudienceTx(preVerified.audience(), preVerified.tenantId(), () -> {
            IdentityAccount locked = repository
                    .lockById(preVerified.audience(), preVerified.tenantId(), preVerified.id())
                    .orElseThrow(() ->
                            CommerceOsException.of(ApiErrorCode.INVALID_CREDENTIALS, "Invalid email or password."));
            if (locked.status() != IdentityStatus.ACTIVE
                    || locked.credentialVersion() != preVerified.credentialVersion()) {
                auditHelper.recordIndependentFailure(
                        preVerified.audience(),
                        preVerified.tenantId(),
                        preVerified.id(),
                        "LOGIN_FAILURE",
                        "auth/login",
                        AuditResult.FAILURE,
                        Map.of("reason", "CREDENTIAL_RACE_OR_DISABLED"));
                throw CommerceOsException.of(ApiErrorCode.INVALID_CREDENTIALS, "Invalid email or password.");
            }

            repository.updateLoginMetadata(locked.audience(), locked.tenantId(), locked.id(), upgradedHash, now);
            AuthSessionState initialState = resolveInitialSessionState(locked);
            IssuedSession issued = sessionService.createSession(locked, initialState, null, response);

            auditHelper.recordInCurrentTx(
                    locked.audience(),
                    locked.tenantId(),
                    locked.id(),
                    "LOGIN_SUCCESS",
                    "auth/login",
                    AuditResult.SUCCESS,
                    Map.of(
                            "authState",
                            initialState.name(),
                            "sessionId",
                            issued.actor().sessionId().toString()));

            return new SessionResponse(
                    true,
                    locked.audience(),
                    locked.id(),
                    locked.displayName(),
                    EmailNormalizer.mask(locked.normalizedEmail()),
                    true,
                    initialState,
                    locked.mfaEnabled(),
                    null,
                    null,
                    issued.idleExpiresAt(),
                    issued.absoluteExpiresAt(),
                    issued.csrfToken());
        });
    }

    private AuthSessionState resolveInitialSessionState(IdentityAccount account) {
        if (account.audience() == AuthAudience.SHOPPER) {
            return AuthSessionState.AUTHENTICATED;
        }
        if (account.mfaEnabled()) {
            return AuthSessionState.MFA_CHALLENGE;
        }
        boolean dynamicMfaMandatory = false;
        if (account.audience() == AuthAudience.MERCHANT) {
            MerchantMfaRequirementPort mfaPort = merchantMfaRequirementProvider.getIfAvailable();
            dynamicMfaMandatory = mfaPort != null && mfaPort.requiresMandatoryMfa(account.id());
        }
        if (account.requiresMfaEnrollment() || dynamicMfaMandatory) {
            return AuthSessionState.MFA_ENROLL_REQUIRED;
        }
        return AuthSessionState.AUTHENTICATED;
    }

    private void dispatchTrustedAuthEmail(
            Template template,
            ResolvedRequestBoundary boundary,
            UUID userId,
            String recipientEmail,
            String rawToken,
            String path,
            Instant expiresAt) {
        String baseOrigin =
                audienceResolver.requireTrustedOriginForEmailLinks(boundary.audience(), boundary.tenantContext());
        String actionUrl = baseOrigin + path + "?token=" + rawToken;
        emailDelivery.dispatchAuthEmail(new AuthEmailMessage(
                template,
                boundary.audience(),
                boundary.tenantContext() != null ? boundary.tenantContext().tenantId() : null,
                userId,
                recipientEmail,
                actionUrl,
                rawToken,
                expiresAt,
                MDC.get("traceId")));
    }

    private SessionResponse toSessionResponse(SessionRecord session, String csrfToken) {
        Instant stepUpExpires = null;
        if (session.mfaVerifiedAt() != null && session.authState() == AuthSessionState.AUTHENTICATED) {
            stepUpExpires = session.mfaVerifiedAt().plus(sessionService.stepUpFreshnessWindow());
        }
        return new SessionResponse(
                true,
                session.audience(),
                session.userId(),
                session.displayName(),
                EmailNormalizer.mask(session.normalizedEmail()),
                session.verifiedAt() != null,
                session.authState(),
                session.mfaEnabled(),
                session.mfaVerifiedAt(),
                stepUpExpires,
                session.expiresAt(),
                session.absoluteExpiresAt(),
                csrfToken);
    }

    private static String validateDisplayName(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            throw CommerceOsException.badRequest("Display name is required.");
        }
        String trimmed = displayName.trim();
        if (trimmed.length() < 2 || trimmed.length() > 120) {
            throw CommerceOsException.badRequest("Display name must be between 2 and 120 characters.");
        }
        return trimmed;
    }

    private <T> T executeInAudienceTx(AuthAudience audience, UUID tenantId, Supplier<T> action) {
        if (audience == AuthAudience.SHOPPER) {
            if (tenantId == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant context is required.");
            }
            return tenantTxExecutor.executeInTenantTransaction(tenantId, action);
        }
        return txTemplate.execute(status -> action.get());
    }

    private void executeInAudienceTxWithoutResult(AuthAudience audience, UUID tenantId, Runnable action) {
        executeInAudienceTx(audience, tenantId, () -> {
            action.run();
            return null;
        });
    }

    private <T> T executeInAudienceReadOnlyTx(AuthAudience audience, UUID tenantId, Supplier<T> action) {
        if (audience == AuthAudience.SHOPPER) {
            if (tenantId == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant context is required.");
            }
            return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, action);
        }
        return action.get();
    }
}
