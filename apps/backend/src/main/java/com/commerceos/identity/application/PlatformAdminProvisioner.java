package com.commerceos.identity.application;

import com.commerceos.identity.internal.audit.IdentityAuditHelper;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.identity.internal.security.EmailNormalizer;
import com.commerceos.identity.internal.security.PasswordService;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Explicit administrative/ops provisioning entry point for {@code platform_users}.
 * Never runs automatically on startup, never embeds default credentials, and is never exposed
 * over public HTTP signup endpoints.
 */
@Service
public class PlatformAdminProvisioner {

    private final IdentityJdbcRepository repository;
    private final PasswordService passwordService;
    private final IdentityAuditHelper auditHelper;
    private final Clock clock;

    public PlatformAdminProvisioner(
            IdentityJdbcRepository repository,
            PasswordService passwordService,
            IdentityAuditHelper auditHelper,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.passwordService = Objects.requireNonNull(passwordService, "passwordService must not be null");
        this.auditHelper = Objects.requireNonNull(auditHelper, "auditHelper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public UUID provisionPlatformAdmin(String rawEmail, String rawPassword, String displayName) {
        String normalizedEmail = EmailNormalizer.normalizeAndValidate(rawEmail);
        passwordService.validateNewPassword(AuthAudience.PLATFORM, rawPassword, normalizedEmail);
        if (displayName == null || displayName.isBlank() || displayName.trim().length() > 120) {
            throw CommerceOsException.badRequest("Display name must be 1 to 120 characters.");
        }
        String cleanName = displayName.trim();
        String encodedHash = passwordService.hash(rawPassword);
        Instant now = clock.instant();
        UUID userId = UUID.randomUUID();

        boolean created = repository.insertIdentity(
                AuthAudience.PLATFORM, userId, null, normalizedEmail, encodedHash, cleanName, now, true, now);
        if (!created) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Platform operator identity already exists.");
        }

        auditHelper.recordInCurrentTx(
                AuthAudience.PLATFORM,
                null,
                userId,
                "PLATFORM_ADMIN_PROVISIONED",
                "platform_users/" + userId,
                AuditResult.SUCCESS,
                Map.of("emailMasked", EmailNormalizer.mask(normalizedEmail), "mfaMandatory", true));

        return userId;
    }
}
