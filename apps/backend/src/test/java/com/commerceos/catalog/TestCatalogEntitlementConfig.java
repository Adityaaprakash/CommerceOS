package com.commerceos.catalog;

import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.CommerceOsException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Isolated test-only entitlement fixture used strictly by catalog integration suites
 * to test CRUD, variant/media flows, concurrency, and tenant isolation without replacing the
 * fail-closed production {@code FailClosedEntitlementChecker}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestCatalogEntitlementConfig {

    @Bean
    @Primary
    public TestEntitlementFixture testCatalogEntitlementChecker() {
        return new TestEntitlementFixture();
    }

    public static final class TestEntitlementFixture implements EntitlementChecker {

        private final Map<UUID, Long> customMaxProducts = new ConcurrentHashMap<>();
        private final Map<UUID, Long> customMaxSkus = new ConcurrentHashMap<>();
        private final Map<UUID, Long> customMaxStorageMb = new ConcurrentHashMap<>();
        private final Map<UUID, Boolean> customAddonsEnabled = new ConcurrentHashMap<>();

        public void setProductLimitOverride(UUID tenantId, long maxUnits) {
            customMaxProducts.put(tenantId, maxUnits);
        }

        public void setSkuLimitOverride(UUID tenantId, long maxUnits) {
            customMaxSkus.put(tenantId, maxUnits);
        }

        public void setStorageMbLimitOverride(UUID tenantId, long maxUnits) {
            customMaxStorageMb.put(tenantId, maxUnits);
        }

        public void setAddonsEnabledOverride(UUID tenantId, boolean enabled) {
            customAddonsEnabled.put(tenantId, enabled);
        }

        public void clearOverrides() {
            customMaxProducts.clear();
            customMaxSkus.clear();
            customMaxStorageMb.clear();
            customAddonsEnabled.clear();
        }

        @Override
        public void requireFeatureEnabled(UUID tenantId, String featureCode) {
            if ("feature_addons_enabled".equals(featureCode)) {
                if (customAddonsEnabled.getOrDefault(tenantId, Boolean.TRUE)) {
                    return;
                }
                throw CommerceOsException.forbidden("Add-ons feature is disabled in catalog test fixture.");
            }
            throw CommerceOsException.forbidden("Feature access is not enabled in catalog test fixture.");
        }

        @Override
        public void requireWithinLimit(UUID tenantId, String entitlementKey, long requestedUnits) {
            long limit = switch (entitlementKey) {
                case "max_products" -> customMaxProducts.getOrDefault(tenantId, 100L);
                case "max_skus" -> customMaxSkus.getOrDefault(tenantId, 200L);
                case "max_storage_mb" -> customMaxStorageMb.getOrDefault(tenantId, 500L);
                default ->
                    throw CommerceOsException.forbidden(
                            "Unsupported entitlement key in catalog test fixture: " + entitlementKey);
            };
            if (requestedUnits > limit) {
                throw CommerceOsException.forbidden("Test entitlement limit exceeded for " + entitlementKey + ".");
            }
        }

        @Override
        public void requireActiveEntitlementAccess(UUID tenantId) {}

        @Override
        public boolean hasFeatureEnabled(UUID tenantId, String featureCode) {
            return "feature_addons_enabled".equals(featureCode)
                    && customAddonsEnabled.getOrDefault(tenantId, Boolean.TRUE);
        }

        @Override
        public String resolveEnforcementGateStatus(UUID tenantId) {
            return "ENFORCED";
        }
    }
}
