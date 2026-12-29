package com.commerceos.tenancy.application;

import com.commerceos.identity.application.MerchantSignupIdentityService;
import com.commerceos.identity.application.MerchantSignupIdentityService.PendingMerchantVerification;
import com.commerceos.identity.application.MerchantSignupIdentityService.VerifiedProvisioningOwner;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceProvisionRequest;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceProvisionResponse;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceSignupAcceptedResponse;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceSignupRequest;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository.IdempotencyRecord;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository.SignupIntentRecord;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Orchestrates pre-tenant self-service merchant signup ({@code POST /api/v1/platform/signup}).
 * Creates an unverified {@code merchant_users} identity and {@code PENDING_VERIFICATION} signup
 * intent without reserving the subdomain or provisioning a tenant prior to email verification.
 * Holds zero database locks during Argon2id hashing or outbound email dispatch.
 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SelfServiceSignupService {

    static final String SIGNUP_IDEMPOTENCY_SCOPE = "SELF_SERVICE_SIGNUP";
    static final String SIGNUP_OPERATION = "MERCHANT_SIGNUP";
    static final String PROVISION_IDEMPOTENCY_SCOPE = "SELF_SERVICE_PROVISION";
    static final String PROVISION_OPERATION = "TENANT_PROVISION";
    static final Duration IDEMPOTENCY_TTL = Duration.ofDays(7);
    static final String STATUS_VERIFICATION_PENDING = "VERIFICATION_PENDING";
    static final String GENERIC_ACCEPTED_MESSAGE =
            "If signup is eligible, check your email for verification instructions.";

    private static final String HMAC_ALG = "HmacSHA256";
    private static final int MIN_HMAC_KEY_BYTES = 32;
    private static final int MIN_NAME_LEN = 2;
    private static final int MAX_NAME_LEN = 120;
    private static final int MAX_IDEMPOTENCY_KEY_LEN = 128;
    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[\\x21-\\x7E]{1,128}$");
    private static final HexFormat HEX = HexFormat.of();

    private final MerchantSignupIdentityService identityService;
    private final TenancyJdbcRepository repository;
    private final TenantProvisioningService tenantProvisioningService;
    private final TenancyProperties properties;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public SelfServiceSignupService(
            MerchantSignupIdentityService identityService,
            TenancyJdbcRepository repository,
            TenantProvisioningService tenantProvisioningService,
            TenancyProperties properties,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.identityService = Objects.requireNonNull(identityService, "identityService must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantProvisioningService =
                Objects.requireNonNull(tenantProvisioningService, "tenantProvisioningService must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public SelfServiceSignupAcceptedResponse submitSignup(
            SelfServiceSignupRequest request, String rawIdempotencyKey, HttpServletRequest httpRequest) {
        Objects.requireNonNull(request, "request must not be null");

        // Fail closed uniformly before touching PostgreSQL so missing email infrastructure never leaks account state.
        identityService.assertSignupInfrastructureReady();
        identityService.checkSignupIpRateLimit(httpRequest);

        String idempotencyKey = validateIdempotencyKey(rawIdempotencyKey);
        String ownerDisplayName =
                normalizeAndValidateDisplayName(request.ownerDisplayName(), "/ownerDisplayName", "Owner display name");
        String storeDisplayName =
                normalizeAndValidateDisplayName(request.storeDisplayName(), "/storeDisplayName", "Store display name");
        String normalizedEmail = identityService.normalizeAndValidateEmail(request.email());
        identityService.checkSignupAccountRateLimit(normalizedEmail);

        if (!Boolean.TRUE.equals(request.termsAccepted())) {
            throw CommerceOsException.validationFailed(
                    "Terms acceptance is required.",
                    List.of(new FieldViolation(
                            "/termsAccepted", "You must accept the terms of service to sign up.", "TERMS_REQUIRED")));
        }

        String normalizedSubdomain = validateSubdomainFormatAndReserved(request.subdomain());
        String passwordHash = identityService.validateAndHashMerchantPassword(request.password(), normalizedEmail);

        String keyHash = sha256Hex(idempotencyKey);
        String requestHash = computeSignupRequestHash(
                normalizedEmail,
                ownerDisplayName,
                storeDisplayName,
                normalizedSubdomain,
                request.password(),
                properties.internalHmacSecret());

        Instant now = clock.instant();
        Optional<PendingMerchantVerification> created = txTemplate.execute(status -> {
            UUID idemId = UUID.randomUUID();
            boolean reserved = repository.tryReservePlatformIdempotency(
                    idemId,
                    SIGNUP_IDEMPOTENCY_SCOPE,
                    SIGNUP_OPERATION,
                    keyHash,
                    requestHash,
                    now.plus(IDEMPOTENCY_TTL),
                    now,
                    null);
            if (!reserved) {
                verifyReplayOrConflict(keyHash, requestHash);
                return Optional.empty();
            }

            if (repository.isSubdomainReserved(normalizedSubdomain)
                    || repository.findTenantBySlug(normalizedSubdomain).isPresent()) {
                throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Subdomain slug is already claimed or reserved.");
            }

            Optional<PendingMerchantVerification> pending = identityService.createUnverifiedMerchantInCurrentTx(
                    normalizedEmail, passwordHash, ownerDisplayName, now);
            if (pending.isPresent()) {
                repository.insertSignupIntent(
                        UUID.randomUUID(),
                        pending.get().merchantUserId(),
                        normalizedSubdomain,
                        storeDisplayName,
                        now,
                        keyHash,
                        pending.get().expiresAt(),
                        now);
            }
            // Never persist merchantUserId or intentId on anonymous pre-tenant idempotency rows.
            repository.completePlatformIdempotency(idemId, null, "ACCEPTED");
            return pending;
        });

        created.ifPresent(identityService::dispatchVerificationEmail);
        return new SelfServiceSignupAcceptedResponse(true, STATUS_VERIFICATION_PENDING, GENERIC_ACCEPTED_MESSAGE);
    }

    /**
     * Atomically provisions a verified merchant's workspace by delegating to
     * {@link TenantProvisioningService#provisionSelfServiceTenant}. Rejects cross-account
     * idempotency-key reuse fail-closed with {@code 403 FORBIDDEN} before disclosing any tenant state.
     */
    public SelfServiceProvisionResponse provisionWorkspace(
            AuthenticatedActor actor,
            SelfServiceProvisionRequest request,
            String rawIdempotencyKey,
            HttpServletRequest httpRequest) {
        Objects.requireNonNull(request, "request must not be null");

        String idempotencyKey = validateIdempotencyKey(rawIdempotencyKey);
        VerifiedProvisioningOwner owner =
                identityService.verifyMerchantForProvisioning(actor, request.email(), request.password(), httpRequest);

        String keyHash = sha256Hex(idempotencyKey);
        String timezone = validateTimezoneOrDefault(request.timezone());
        Instant now = clock.instant();

        // Fail closed immediately on cross-account key reuse even before resolving pending intents.
        Optional<IdempotencyRecord> existingIdem =
                repository.findPlatformIdempotency(PROVISION_IDEMPOTENCY_SCOPE, PROVISION_OPERATION, keyHash);
        if (existingIdem.isPresent() && !Objects.equals(existingIdem.get().actorUserId(), owner.merchantUserId())) {
            throw CommerceOsException.forbidden("Access denied.");
        }

        ResolvedProvisionSpec spec = resolveProvisionSpec(owner, request, existingIdem, timezone, now);
        String requestHash = computeProvisionRequestHash(
                owner.merchantUserId(),
                spec.normalizedSubdomain(),
                spec.storeDisplayName(),
                timezone,
                properties.internalHmacSecret());

        ProvisionTenantCommand command = new ProvisionTenantCommand(
                "ss:" + keyHash,
                spec.normalizedSubdomain(),
                spec.storeDisplayName(),
                timezone,
                owner.normalizedEmail(),
                null);
        ProvisionTenantResult result = tenantProvisioningService.provisionSelfServiceTenant(
                command,
                owner.merchantUserId(),
                keyHash,
                requestHash,
                tenantId -> repository.markSignupIntentsCompleted(
                        owner.merchantUserId(), spec.normalizedSubdomain(), spec.intentId(), tenantId, now));

        return new SelfServiceProvisionResponse(
                result.tenantId(),
                result.slug(),
                result.primaryHost(),
                result.status(),
                result.storefrontPublished(),
                SystemRole.OWNER.name(),
                !owner.mfaEnabled(),
                result.idempotentReplay());
    }

    private ResolvedProvisionSpec resolveProvisionSpec(
            VerifiedProvisioningOwner owner,
            SelfServiceProvisionRequest request,
            Optional<IdempotencyRecord> existingIdem,
            String timezone,
            Instant now) {
        boolean hasSubdomain = hasText(request.subdomain());
        boolean hasStoreName = hasText(request.storeDisplayName());
        if (!hasSubdomain) {
            return resolveIntentBasedSpec(owner, request, existingIdem, hasStoreName, now);
        }
        return resolveExplicitSubdomainSpec(owner, request, existingIdem, hasStoreName, now);
    }

    private ResolvedProvisionSpec resolveIntentBasedSpec(
            VerifiedProvisioningOwner owner,
            SelfServiceProvisionRequest request,
            Optional<IdempotencyRecord> existingIdem,
            boolean hasStoreName,
            Instant now) {
        Optional<SignupIntentRecord> latestPending =
                repository.findLatestPendingSignupIntent(owner.merchantUserId(), now);
        if (latestPending.isPresent()) {
            SignupIntentRecord intent = latestPending.get();
            return new ResolvedProvisionSpec(
                    intent.id(),
                    intent.normalizedSubdomain(),
                    resolveOptionalStoreName(request.storeDisplayName(), hasStoreName, intent.storeDisplayName()));
        }
        if (existingIdem.isPresent() && existingIdem.get().resourceId() != null) {
            TenantRecord existingTenant = repository
                    .findTenantById(existingIdem.get().resourceId())
                    .orElseThrow(() -> CommerceOsException.conflict("Provisioned tenant record not found."));
            return new ResolvedProvisionSpec(
                    null,
                    existingTenant.slug(),
                    resolveOptionalStoreName(request.storeDisplayName(), hasStoreName, existingTenant.name()));
        }
        throw CommerceOsException.validationFailed(
                "No pending signup intent was found for this merchant.",
                List.of(new FieldViolation(
                        "/subdomain",
                        "Provide subdomain, storeDisplayName, and termsAccepted=true to provision a workspace.",
                        "REQUIRED")));
    }

    private ResolvedProvisionSpec resolveExplicitSubdomainSpec(
            VerifiedProvisioningOwner owner,
            SelfServiceProvisionRequest request,
            Optional<IdempotencyRecord> existingIdem,
            boolean hasStoreName,
            Instant now) {
        String normalizedSubdomain = validateSubdomainFormatAndReserved(request.subdomain());
        Optional<SignupIntentRecord> matchingIntent =
                repository.findPendingSignupIntentForSubdomain(owner.merchantUserId(), normalizedSubdomain, now);
        String storeName = resolveExplicitStoreName(request.storeDisplayName(), hasStoreName, matchingIntent);
        if (matchingIntent.isEmpty() && existingIdem.isEmpty() && !Boolean.TRUE.equals(request.termsAccepted())) {
            throw CommerceOsException.validationFailed(
                    "Terms acceptance is required.",
                    List.of(new FieldViolation(
                            "/termsAccepted",
                            "You must accept the terms of service to provision a workspace.",
                            "TERMS_REQUIRED")));
        }
        return new ResolvedProvisionSpec(
                matchingIntent.map(SignupIntentRecord::id).orElse(null), normalizedSubdomain, storeName);
    }

    private String resolveOptionalStoreName(String rawStoreName, boolean hasStoreName, String fallback) {
        return hasStoreName
                ? normalizeAndValidateDisplayName(rawStoreName, "/storeDisplayName", "Store display name")
                : fallback;
    }

    private String resolveExplicitStoreName(
            String rawStoreName, boolean hasStoreName, Optional<SignupIntentRecord> matchingIntent) {
        if (hasStoreName) {
            return normalizeAndValidateDisplayName(rawStoreName, "/storeDisplayName", "Store display name");
        }
        if (matchingIntent.isPresent()) {
            return matchingIntent.get().storeDisplayName();
        }
        throw CommerceOsException.validationFailed(
                "Store display name is required.",
                List.of(new FieldViolation("/storeDisplayName", "Store display name is required.", "REQUIRED")));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private record ResolvedProvisionSpec(UUID intentId, String normalizedSubdomain, String storeDisplayName) {}

    private static String validateTimezoneOrDefault(String rawTimezone) {
        String candidate = (rawTimezone == null || rawTimezone.isBlank()) ? "Asia/Kolkata" : rawTimezone.trim();
        try {
            ZoneId.of(candidate);
            return candidate;
        } catch (RuntimeException ex) {
            throw CommerceOsException.validationFailed(
                    "Invalid timezone identifier.",
                    List.of(new FieldViolation("/timezone", "Timezone must be a valid IANA zone ID.", "INVALID")));
        }
    }

    static String computeProvisionRequestHash(
            UUID ownerMerchantUserId,
            String normalizedSubdomain,
            String storeDisplayName,
            String timezone,
            String base64HmacKey) {
        byte[] key = decodeHmacKey(base64HmacKey);
        String canonical = String.join(
                "\n",
                "PROVISION_REQ_V1",
                ownerMerchantUserId.toString(),
                normalizedSubdomain,
                storeDisplayName,
                timezone);
        return hmacSha256Hex(key, canonical);
    }

    private void verifyReplayOrConflict(String keyHash, String requestHash) {
        IdempotencyRecord existing = repository
                .lockPlatformIdempotency(SIGNUP_IDEMPOTENCY_SCOPE, SIGNUP_OPERATION, keyHash)
                .orElseThrow(() -> CommerceOsException.conflict("Idempotency state changed concurrently."));
        if (!MessageDigest.isEqual(
                existing.requestHash().getBytes(StandardCharsets.UTF_8),
                requestHash.getBytes(StandardCharsets.UTF_8))) {
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT, "Idempotency-Key was already used with a different payload.");
        }
    }

    private String validateSubdomainFormatAndReserved(String rawSubdomain) {
        Set<String> extraReserved = properties.reservedSubdomains().stream()
                .filter(Objects::nonNull)
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        return SubdomainPolicy.normalizeAndValidateSlug(rawSubdomain, extraReserved);
    }

    static String validateIdempotencyKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header is required.",
                    List.of(new FieldViolation("/Idempotency-Key", "Idempotency-Key header is required.", "REQUIRED")));
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LEN
                || !IDEMPOTENCY_KEY_PATTERN.matcher(trimmed).matches()) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header format is invalid.",
                    List.of(new FieldViolation(
                            "/Idempotency-Key",
                            "Idempotency-Key must be 1 to 128 visible ASCII characters.",
                            "INVALID_FORMAT")));
        }
        return trimmed;
    }

    static String normalizeAndValidateDisplayName(String raw, String pointer, String label) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.validationFailed(
                    label + " is required.", List.of(new FieldViolation(pointer, label + " is required.", "REQUIRED")));
        }
        String normalized = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC);
        if (normalized.length() < MIN_NAME_LEN || normalized.length() > MAX_NAME_LEN) {
            throw CommerceOsException.validationFailed(
                    label + " length is invalid.",
                    List.of(new FieldViolation(
                            pointer,
                            label + " must be between " + MIN_NAME_LEN + " and " + MAX_NAME_LEN + " characters.",
                            "INVALID_SIZE")));
        }
        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            i += Character.charCount(cp);
            if (isDisallowedCodePoint(cp)) {
                throw CommerceOsException.validationFailed(
                        label + " contains prohibited characters.",
                        List.of(new FieldViolation(
                                pointer,
                                label + " contains prohibited control or bidirectional formatting characters.",
                                "INVALID_CHARACTERS")));
            }
        }
        return normalized;
    }

    private static boolean isDisallowedCodePoint(int cp) {
        if (cp <= 0x1F || (cp >= 0x7F && cp <= 0x9F)) {
            return true;
        }
        if ((cp >= 0x202A && cp <= 0x202E) || (cp >= 0x2066 && cp <= 0x2069)) {
            return true;
        }
        return cp == 0x200E || cp == 0x200F || cp == 0x061C || Character.getType(cp) == Character.FORMAT;
    }

    static String computeSignupRequestHash(
            String normalizedEmail,
            String ownerDisplayName,
            String storeDisplayName,
            String normalizedSubdomain,
            String rawPassword,
            String base64HmacKey) {
        byte[] key = decodeHmacKey(base64HmacKey);
        // Keyed nested HMAC ensures password changes trigger IDEMPOTENCY_CONFLICT without storing reversible data.
        String passwordDigest = hmacSha256Hex(key, "SIGNUP_PW_V1\n" + rawPassword);
        String canonical = String.join(
                "\n",
                "SIGNUP_REQ_V1",
                normalizedEmail,
                ownerDisplayName,
                storeDisplayName,
                normalizedSubdomain,
                "termsAccepted=true",
                passwordDigest);
        return hmacSha256Hex(key, canonical);
    }

    private static byte[] decodeHmacKey(String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Signup HMAC key is not configured.");
        }
        final byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Signup HMAC key configuration is invalid.");
        }
        if (decoded.length < MIN_HMAC_KEY_BYTES) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Signup HMAC key must be at least 256 bits.");
        }
        return decoded;
    }

    private static String hmacSha256Hex(byte[] key, String input) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(key, HMAC_ALG));
            return HEX.formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
