package com.commerceos.identity.application;

import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityAccount;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityStatus;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.identity.internal.security.EmailNormalizer;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Narrow public facade exported by {@code identity} for tenant-scoped shopper lookups, active
 * display-name synchronization, and DPDP anonymization (credential scrub + session/token
 * revocation) without exposing password hashes or internal repositories.
 */
@Service
public class ShopperIdentityPort {

    private final IdentityJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ShopperIdentityPort(IdentityJdbcRepository repository, TenantTransactionExecutor tenantTxExecutor) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record ShopperIdentityView(
            UUID shopperIdentityId,
            UUID tenantId,
            String normalizedEmail,
            String maskedEmail,
            String displayName,
            boolean active,
            boolean emailVerified,
            Instant verifiedAt,
            Instant lastLoginAt) {}

    public Optional<ShopperIdentityView> findShopperById(UUID tenantId, UUID shopperIdentityId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (shopperIdentityId == null) {
            return Optional.empty();
        }
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return repository
                .findById(AuthAudience.SHOPPER, tenantId, shopperIdentityId)
                .map(ShopperIdentityPort::toView);
    }

    public Map<UUID, ShopperIdentityView> findShoppersByIds(UUID tenantId, List<UUID> shopperIdentityIds) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (shopperIdentityIds == null || shopperIdentityIds.isEmpty()) {
            return Map.of();
        }
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return repository.findShoppersByIds(tenantId, shopperIdentityIds).stream()
                .map(ShopperIdentityPort::toView)
                .collect(Collectors.toMap(ShopperIdentityView::shopperIdentityId, Function.identity(), (a, b) -> a));
    }

    public Optional<ShopperIdentityView> findShopperByEmail(UUID tenantId, String rawEmail) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (rawEmail == null || rawEmail.isBlank()) {
            return Optional.empty();
        }
        String normalized = EmailNormalizer.normalizeAndValidate(rawEmail);
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return repository
                .findByEmail(AuthAudience.SHOPPER, tenantId, normalized)
                .map(ShopperIdentityPort::toView);
    }

    public void syncDisplayNameIfActive(UUID tenantId, UUID shopperIdentityId, String displayName, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shopperIdentityId, "shopperIdentityId must not be null");
        Objects.requireNonNull(displayName, "displayName must not be null");
        Objects.requireNonNull(now, "now must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        repository.updateShopperDisplayNameIfActive(tenantId, shopperIdentityId, displayName, now);
    }

    public boolean anonymizeShopperIdentity(
            UUID tenantId, UUID shopperIdentityId, String anonymizedDisplayName, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shopperIdentityId, "shopperIdentityId must not be null");
        Objects.requireNonNull(anonymizedDisplayName, "anonymizedDisplayName must not be null");
        Objects.requireNonNull(now, "now must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return repository.anonymizeShopperIdentity(tenantId, shopperIdentityId, anonymizedDisplayName, now);
    }

    private static ShopperIdentityView toView(IdentityAccount account) {
        return new ShopperIdentityView(
                account.id(),
                account.tenantId(),
                account.normalizedEmail(),
                EmailNormalizer.mask(account.normalizedEmail()),
                account.displayName(),
                account.status() == IdentityStatus.ACTIVE,
                account.verifiedAt() != null,
                account.verifiedAt(),
                account.lastLoginAt());
    }
}
