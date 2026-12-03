package com.commerceos.shared.security;

import java.time.Instant;
import java.util.UUID;

/**
 * Transactional domain event emitted when a tenant-scoped shopper identity is registered.
 */
public record ShopperRegisteredEvent(
        UUID tenantId, UUID shopperIdentityId, String normalizedEmail, String displayName, Instant occurredAt) {}
