package com.commerceos.identity.application;

import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityAccount;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityStatus;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.identity.internal.security.EmailNormalizer;
import com.commerceos.shared.security.AuthAudience;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Narrow public lookup facade exposing sanitized merchant identity metadata to {@code tenancy}
 * without leaking credentials, password hashes, or internal repositories.
 */
@Service
public class MerchantIdentityLookupService {

    private final IdentityJdbcRepository repository;

    public MerchantIdentityLookupService(IdentityJdbcRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    public record MerchantIdentitySummary(
            UUID userId,
            String normalizedEmail,
            String maskedEmail,
            String displayName,
            boolean active,
            boolean emailVerified,
            boolean mfaEnabled) {}

    public Optional<MerchantIdentitySummary> findByUserId(UUID merchantUserId) {
        if (merchantUserId == null) {
            return Optional.empty();
        }
        return repository
                .findById(AuthAudience.MERCHANT, null, merchantUserId)
                .map(MerchantIdentityLookupService::toSummary);
    }

    public Optional<MerchantIdentitySummary> findByEmail(String rawEmail) {
        if (rawEmail == null || rawEmail.isBlank()) {
            return Optional.empty();
        }
        String normalized = EmailNormalizer.normalizeAndValidate(rawEmail);
        return repository
                .findByEmail(AuthAudience.MERCHANT, null, normalized)
                .map(MerchantIdentityLookupService::toSummary);
    }

    private static MerchantIdentitySummary toSummary(IdentityAccount account) {
        return new MerchantIdentitySummary(
                account.id(),
                account.normalizedEmail(),
                EmailNormalizer.mask(account.normalizedEmail()),
                account.displayName(),
                account.status() == IdentityStatus.ACTIVE,
                account.verifiedAt() != null,
                account.mfaEnabled());
    }
}
