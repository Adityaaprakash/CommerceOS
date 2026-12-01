package com.commerceos.tenancy.application;

import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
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

    public Optional<TenantRecord> findTenantById(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.findTenantById(tenantId);
    }

    public Optional<TenantRecord> lockTenantById(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.lockTenantById(tenantId);
    }

    public Optional<GstRegistrationType> findGstRegistrationType(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return repository.findGstRegistrationType(tenantId);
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
}
