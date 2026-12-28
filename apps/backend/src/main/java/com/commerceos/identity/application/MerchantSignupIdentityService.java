package com.commerceos.identity.application;

import com.commerceos.identity.internal.audit.IdentityAuditHelper;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.domain.IdentityPoolModels.TokenPurpose;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.AuthEmailMessage;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.Template;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter.Action;
import com.commerceos.identity.internal.security.AudienceResolver;
import com.commerceos.identity.internal.security.EmailNormalizer;
import com.commerceos.identity.internal.security.PasswordService;
import com.commerceos.identity.internal.security.TokenDigest;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.security.AuthAudience;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

/**
 * Narrow public facade in {@code identity.application} supporting self-service merchant signup
 * without exposing {@code identity.internal.*} repositories, hashing internals, or raw tokens.
 * All caller-supplied verification emails are dispatched strictly outside database transactions.
 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MerchantSignupIdentityService {

    private final IdentityJdbcRepository repository;
    private final PasswordService passwordService;
    private final RedisAuthRateLimiter rateLimiter;
    private final AuthEmailDeliveryPort emailDelivery;
    private final AudienceResolver audienceResolver;
    private final IdentityAuditHelper auditHelper;
    private final AuthProperties properties;

    public MerchantSignupIdentityService(
            IdentityJdbcRepository repository,
            PasswordService passwordService,
            RedisAuthRateLimiter rateLimiter,
            AuthEmailDeliveryPort emailDelivery,
            AudienceResolver audienceResolver,
            IdentityAuditHelper auditHelper,
            AuthProperties properties) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.passwordService = Objects.requireNonNull(passwordService, "passwordService must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.emailDelivery = Objects.requireNonNull(emailDelivery, "emailDelivery must not be null");
        this.audienceResolver = Objects.requireNonNull(audienceResolver, "audienceResolver must not be null");
        this.auditHelper = Objects.requireNonNull(auditHelper, "auditHelper must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    /**
     * Created unverified merchant identity plus transient verification email dispatch metadata.
     * Raw verification tokens must never be persisted, audited, logged, or returned to API clients.
     */
    public record PendingMerchantVerification(
            UUID merchantUserId, String normalizedEmail, String rawVerifyToken, Instant expiresAt) {
        @Override
        public String toString() {
            return "PendingMerchantVerification[merchantUserId=" + merchantUserId
                    + ", email=" + EmailNormalizer.mask(normalizedEmail)
                    + ", expiresAt=" + expiresAt
                    + ", token=[REDACTED]]";
        }
    }

    public void assertSignupInfrastructureReady() {
        audienceResolver.requireTrustedOriginForEmailLinks(AuthAudience.MERCHANT, null);
        emailDelivery.assertDeliveryReady();
    }

    public void checkSignupIpRateLimit(HttpServletRequest request) {
        rateLimiter.checkIpLimit(Action.SIGNUP, AuthAudience.MERCHANT, null, request);
    }

    public void checkSignupAccountRateLimit(String normalizedEmail) {
        rateLimiter.checkAccountLimit(Action.SIGNUP, AuthAudience.MERCHANT, null, normalizedEmail);
    }

    public String normalizeAndValidateEmail(String rawEmail) {
        return EmailNormalizer.normalizeAndValidate(rawEmail);
    }

    public String validateAndHashMerchantPassword(String rawPassword, String normalizedEmail) {
        passwordService.validateNewPassword(AuthAudience.MERCHANT, rawPassword, normalizedEmail);
        return passwordService.hash(rawPassword);
    }

    /**
     * Inserts a new unverified {@code merchant_users} record and single-use SHA-256 verification
     * token inside the caller's active database transaction. Returns {@link Optional#empty()}
     * without mutating existing records when {@code normalizedEmail} is already registered.
     */
    public Optional<PendingMerchantVerification> createUnverifiedMerchantInCurrentTx(
            String normalizedEmail, String passwordHash, String ownerDisplayName, Instant now) {
        Objects.requireNonNull(normalizedEmail, "normalizedEmail must not be null");
        Objects.requireNonNull(passwordHash, "passwordHash must not be null");
        Objects.requireNonNull(ownerDisplayName, "ownerDisplayName must not be null");
        Objects.requireNonNull(now, "now must not be null");

        UUID userId = UUID.randomUUID();
        boolean inserted = repository.insertIdentity(
                AuthAudience.MERCHANT, userId, null, normalizedEmail, passwordHash, ownerDisplayName, null, false, now);
        if (!inserted) {
            auditHelper.recordInCurrentTx(
                    AuthAudience.MERCHANT,
                    null,
                    null,
                    "MERCHANT_SIGNUP_DUPLICATE",
                    "platform/signup",
                    AuditResult.FAILURE,
                    Map.of("emailMasked", EmailNormalizer.mask(normalizedEmail)));
            return Optional.empty();
        }

        String rawVerifyToken = TokenDigest.generateOpaqueToken();
        String tokenHash = TokenDigest.sha256Hex(rawVerifyToken);
        Instant expiresAt = now.plus(properties.tokens().verifyEmailTtl());
        repository.replaceVerificationToken(
                AuthAudience.MERCHANT,
                null,
                userId,
                normalizedEmail,
                TokenPurpose.VERIFY_EMAIL,
                UUID.randomUUID(),
                tokenHash,
                expiresAt,
                now);
        auditHelper.recordInCurrentTx(
                AuthAudience.MERCHANT,
                null,
                userId,
                "MERCHANT_SIGNUP_REGISTERED",
                "platform/signup",
                AuditResult.SUCCESS,
                Map.of("emailMasked", EmailNormalizer.mask(normalizedEmail)));
        return Optional.of(new PendingMerchantVerification(userId, normalizedEmail, rawVerifyToken, expiresAt));
    }

    public boolean dispatchVerificationEmail(PendingMerchantVerification pending) {
        Objects.requireNonNull(pending, "pending must not be null");
        String baseOrigin = audienceResolver.requireTrustedOriginForEmailLinks(AuthAudience.MERCHANT, null);
        String actionUrl = baseOrigin + "/auth/verify-email?token=" + pending.rawVerifyToken();
        return emailDelivery.dispatchAuthEmail(new AuthEmailMessage(
                Template.VERIFY_EMAIL,
                AuthAudience.MERCHANT,
                null,
                pending.merchantUserId(),
                pending.normalizedEmail(),
                actionUrl,
                pending.rawVerifyToken(),
                pending.expiresAt(),
                MDC.get("traceId")));
    }

    public void recordSignupRejected(String reason, String maskedEmail) {
        Map<String, Object> metadata =
                maskedEmail != null ? Map.of("reason", reason, "emailMasked", maskedEmail) : Map.of("reason", reason);
        auditHelper.recordIndependentFailure(
                AuthAudience.MERCHANT,
                null,
                null,
                "MERCHANT_SIGNUP_REJECTED",
                "platform/signup",
                AuditResult.DENIED,
                metadata);
    }
}
