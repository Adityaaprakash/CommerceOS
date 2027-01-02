package com.commerceos.tenancy.application;

import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantTaxSettings;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Public read facade exported by the {@code tenancy} module for downstream platform operations
 * (such as bounded tenant discovery by outbox workers and tenant tax/lifecycle checks) without
 * leaking persistence internals.
 */
@Service
public class TenantDirectory {

    private final TenancyJdbcRepository repository;

    public TenantDirectory(TenancyJdbcRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    public List<UUID> findPollableTenantIds(int limit, UUID afterTenantId) {
        if (limit < 1 || limit > 500) {
            throw new IllegalArgumentException("limit must be between 1 and 500");
        }
        return repository.findPollableTenantIds(limit, afterTenantId);
    }

    public List<UUID> findContinuityTenantIds(int limit, UUID afterTenantId) {
        if (limit < 1 || limit > 500) {
            throw new IllegalArgumentException("limit must be between 1 and 500");
        }
        return repository.findContinuityTenantIds(limit, afterTenantId);
    }

    public Optional<TenantRecord> findTenantById(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.findTenantById(tenantId);
    }

    public Optional<TenantRecord> lockTenantById(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.lockTenantById(tenantId);
    }

    public Optional<TenantRecord> lockTenantForAuthorization(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.lockTenantForAuthorization(tenantId);
    }

    public Optional<GstRegistrationType> findGstRegistrationType(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.findGstRegistrationType(tenantId);
    }

    public Optional<TenantTaxSettings> findTaxSettings(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.findTenantSettingsReadOnly(tenantId).map(TenantDirectory::toTaxSettings);
    }

    /** Read the store-wide COD switch in the current tenant transaction. */
    public boolean isCodEnabled(UUID tenantId) {
        return repository
                .findTenantSettingsReadOnly(tenantId)
                .map(TenantModels.TenantSettingsRecord::codEnabled)
                .orElse(false);
    }

    private static TenantTaxSettings toTaxSettings(TenantModels.TenantSettingsRecord s) {
        return new TenantTaxSettings(
                s.tenantId(),
                s.gstRegistrationType(),
                s.gstin(),
                s.registeredStateCode(),
                s.taxInclusivePricing(),
                s.fiscalSeries(),
                s.version(),
                s.updatedAt());
    }

    public int findReservationTtlMinutes(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.findReservationTtlMinutes(tenantId).orElse(15);
    }

    public void updateReservationTtlMinutes(UUID tenantId, int ttlMinutes) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (ttlMinutes < 5 || ttlMinutes > 30) {
            throw new IllegalArgumentException("reservationTtlMinutes must be between 5 and 30");
        }
        repository.updateReservationTtlMinutes(tenantId, ttlMinutes);
    }

    public Optional<PublicTenantProfile> findPublicTenantProfile(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.findPublicTenantProfile(tenantId);
    }

    public Optional<TenantRecord> findTenantBySlug(String slug) {
        if (slug == null || slug.isBlank()) {
            return Optional.empty();
        }
        return repository.findTenantBySlug(slug.trim().toLowerCase(java.util.Locale.ROOT));
    }

    public Optional<TenantDomainRecord> findPrimaryVerifiedDomain(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.findPrimaryVerifiedDomain(tenantId);
    }

    /**
     * Marks a locked {@code ACTIVE} tenant's storefront published and records {@code published_at}
     * inside the caller's active tenant transaction.
     */
    public void markStorefrontPublished(UUID tenantId, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        repository.updateStorefrontPublished(tenantId, true, now);
        repository.updateOnboardingPublishedAt(tenantId, now, now);
    }

    /**
     * Moves an {@code ACTIVE} workspace into {@code RESTRICTED} mode inside the caller's locked
     * transaction, preserving {@code storefront_published} and existing commerce data.
     */
    public boolean transitionTenantToRestrictedIfActive(UUID tenantId, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        return repository.transitionTenantToRestrictedIfActive(tenantId, now);
    }

    /**
     * Restores a {@code RESTRICTED} workspace to {@code ACTIVE} inside the caller's locked
     * transaction once verified subscription payment recovery is recorded.
     */
    public boolean restoreTenantActiveFromRestrictedIfEligible(UUID tenantId, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        return repository.restoreTenantActiveFromRestrictedIfEligible(tenantId, now);
    }
}
