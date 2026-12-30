package com.commerceos.storefront.internal.cache;

import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.storefront.application.StorefrontCdnPurgePort;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Durable outbox consumer handling {@code STOREFRONT_CONTENT_INVALIDATED}. Enforces monotonic
 * version fencing and idempotency for duplicate/out-of-order delivery, and surfaces Redis outages
 * as retryable {@link OutboxHandlingException} failures so {@code OutboxCoordinator} retries.
 */
@Component
public class StorefrontCacheInvalidationOutboxHandler implements OutboxEventHandler {

    public static final String EVENT_TYPE = "STOREFRONT_CONTENT_INVALIDATED";
    public static final String CONSUMER_GROUP = "STOREFRONT_CACHE";

    private final StorefrontCacheService cacheService;
    private final StorefrontCdnPurgePort cdnPurgePort;
    private final JsonMapper jsonMapper;

    public StorefrontCacheInvalidationOutboxHandler(
            StorefrontCacheService cacheService, StorefrontCdnPurgePort cdnPurgePort, JsonMapper jsonMapper) {
        this.cacheService = Objects.requireNonNull(cacheService, "cacheService must not be null");
        this.cdnPurgePort = Objects.requireNonNull(cdnPurgePort, "cdnPurgePort must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    @Override
    public boolean supports(OutboxClaim claim) {
        return claim != null && claim.scope() == OutboxScope.TENANT && EVENT_TYPE.equals(claim.eventType());
    }

    @Override
    public String consumerGroup() {
        return CONSUMER_GROUP;
    }

    @Override
    public void handle(OutboxClaim claim) {
        Objects.requireNonNull(claim, "claim must not be null");
        if (claim.tenantId() == null) {
            throw new OutboxHandlingException(
                    "MISSING_TENANT_ID", "Storefront invalidation event requires tenantId.", true);
        }
        String rawScope;
        long invalidationSeq;
        try {
            JsonNode payload = jsonMapper.readTree(claim.safePayloadJson());
            rawScope = payload.path("scope").asString("");
            invalidationSeq = payload.path("invalidationSeq").asLong(claim.aggregateVersion());
        } catch (JacksonException ex) {
            throw new OutboxHandlingException(
                    "INVALID_INVALIDATION_PAYLOAD", "Failed to parse storefront invalidation payload.", true);
        }

        String normalizedScope = normalizeScope(rawScope);
        try {
            boolean applied = cacheService.invalidateFencedStrict(claim.tenantId(), normalizedScope, invalidationSeq);
            if (applied) {
                cdnPurgePort.purgeTenantContent(claim.tenantId(), normalizedScope, invalidationSeq);
            }
        } catch (DataAccessException ex) {
            throw new OutboxHandlingException(
                    "REDIS_CACHE_UNAVAILABLE", "Redis cache unavailable during storefront invalidation.", false);
        }
    }

    private static String normalizeScope(String rawScope) {
        if (StorefrontCacheService.SCOPE_THEME.equals(rawScope)) {
            return StorefrontCacheService.SCOPE_THEME;
        }
        if (rawScope != null && rawScope.startsWith(StorefrontCacheService.SCOPE_PAGE_PREFIX)) {
            String slug = rawScope.substring(StorefrontCacheService.SCOPE_PAGE_PREFIX.length());
            return StorefrontCacheService.SCOPE_PAGE_PREFIX + StorefrontSchemaPolicy.normalizePageSlug(slug);
        }
        throw new OutboxHandlingException(
                "INVALID_INVALIDATION_SCOPE", "Unsupported storefront invalidation scope.", true);
    }
}
