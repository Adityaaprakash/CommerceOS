package com.commerceos.shared.audit;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable global platform-level audit command recorded to platform_audit_logs.
 */
public record PlatformAuditEntry(
        String actorId,
        ActorType actorType,
        String action,
        String resource,
        UUID targetTenantId,
        AuditResult result,
        Map<String, Object> metadata,
        Instant occurredAt,
        String correlationId) {

    public PlatformAuditEntry {
        Objects.requireNonNull(actorType, "actorType must not be null");
        if (actorType == ActorType.SHOPPER) {
            throw new IllegalArgumentException("platform_audit_logs does not accept SHOPPER actorType");
        }
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("action must not be blank");
        }
        if (resource == null || resource.isBlank()) {
            throw new IllegalArgumentException("resource must not be blank");
        }
        Objects.requireNonNull(result, "result must not be null");
        metadata = SafeMetadataSanitizer.sanitizeMap(metadata);
    }
}
