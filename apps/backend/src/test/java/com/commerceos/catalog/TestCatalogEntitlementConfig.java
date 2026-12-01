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
 * Isolated test-only entitlement fixture used strictly by Phase 3A catalog integration suites
 * to test CRUD, concurrency, and tenant isolation without replacing the fail-closed production
 * {@code FailClosedEntitlementChecker}.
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

        public void setProductLimitOverride(UUID tenantId, long maxUnits) {
            customMaxProducts.put(tenantId, maxUnits);
        }

        public void clearOverrides() {
            customMaxProducts.clear();
        }

        @Override
        public void requireFeatureEnabled(UUID tenantId, String featureCode) {
            throw CommerceOsException.forbidden("Feature access is not enabled in Phase 3A test fixture.");
        }

        @Override
        public void requireWithinLimit(UUID tenantId, String entitlementKey, long requestedUnits) {
            if (!"max_products".equals(entitlementKey)) {
                throw CommerceOsException.forbidden("Unsupported entitlement key in Phase 3A test fixture.");
            }
            long limit = customMaxProducts.getOrDefault(tenantId, 100L);
            if (requestedUnits > limit) {
                throw CommerceOsException.forbidden("Test entitlement limit exceeded for max_products.");
            }
        }
    }
}
