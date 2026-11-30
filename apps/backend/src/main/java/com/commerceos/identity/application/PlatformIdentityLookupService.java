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
 * Narrow public lookup facade exposing active platform operator identity summaries to
 * {@code platformops} support-grant validation without exposing internal credential state.
 */
@Service
public class PlatformIdentityLookupService {

    private final IdentityJdbcRepository repository;

    public PlatformIdentityLookupService(IdentityJdbcRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    public record PlatformOperatorSummary(
            UUID userId, String maskedEmail, String displayName, boolean active, boolean mfaEnabled) {}

    public Optional<PlatformOperatorSummary> findByUserId(UUID platformUserId) {
        if (platformUserId == null) {
            return Optional.empty();
        }
        return repository
                .findById(AuthAudience.PLATFORM, null, platformUserId)
                .map(PlatformIdentityLookupService::toSummary);
    }

    private static PlatformOperatorSummary toSummary(IdentityAccount account) {
        return new PlatformOperatorSummary(
                account.id(),
                EmailNormalizer.mask(account.normalizedEmail()),
                account.displayName(),
                account.status() == IdentityStatus.ACTIVE,
                account.mfaEnabled());
    }
}
