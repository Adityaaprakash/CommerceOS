package com.commerceos.tenancy.internal.cache;

import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxScope;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Durable outbox consumer handling {@code DOMAIN_ROUTING_INVALIDATED}. Applies monotonic Lua
 * version fencing for duplicate and out-of-order deliveries and surfaces Redis outages as
 * retryable {@link OutboxHandlingException} failures.
 */
@Component
public class DomainRoutingInvalidationOutboxHandler implements OutboxEventHandler {

    public static final String EVENT_TYPE = "DOMAIN_ROUTING_INVALIDATED";
    public static final String CONSUMER_GROUP = "TENANT_DOMAIN_CACHE";

    private final DomainRoutingCacheService cacheService;
    private final JsonMapper jsonMapper;

    public DomainRoutingInvalidationOutboxHandler(DomainRoutingCacheService cacheService, JsonMapper jsonMapper) {
        this.cacheService = Objects.requireNonNull(cacheService, "cacheService must not be null");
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
                    "MISSING_TENANT_ID", "Domain routing invalidation event requires tenantId.", true);
        }
        final String host;
        final long versionSeq;
        try {
            JsonNode payload = jsonMapper.readTree(claim.safePayloadJson());
            host = payload.path("host").asString("");
            versionSeq = payload.path("version").asLong(claim.aggregateVersion());
        } catch (JacksonException ex) {
            throw new OutboxHandlingException(
                    "INVALID_DOMAIN_INVALIDATION_PAYLOAD", "Failed to parse domain invalidation payload.", true);
        }
        if (host.isBlank()) {
            throw new OutboxHandlingException(
                    "MISSING_DOMAIN_HOST", "Domain routing invalidation payload requires host.", true);
        }
        try {
            cacheService.invalidateHostFencedStrict(host, versionSeq);
        } catch (DataAccessException ex) {
            throw new OutboxHandlingException(
                    "REDIS_CACHE_UNAVAILABLE", "Redis cache unavailable during domain invalidation.", false);
        }
    }
}
