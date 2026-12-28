package com.commerceos.tenancy.application;

import com.commerceos.identity.application.MerchantSignupIdentityService;
import com.commerceos.identity.application.MerchantSignupIdentityService.PendingMerchantVerification;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceSignupAcceptedResponse;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceSignupRequest;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository.IdempotencyRecord;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
    private final TenancyProperties properties;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public SelfServiceSignupService(
            MerchantSignupIdentityService identityService,
            TenancyJdbcRepository repository,
            TenancyProperties properties,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.identityService = Objects.requireNonNull(identityService, "identityService must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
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
