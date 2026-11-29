package com.commerceos.shared.audit;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable tenant-scoped audit command enforcing explicit tenant scope and metadata redaction.
 */
public record TenantAuditEntry(
        UUID tenantId,
        String actorId,
        ActorType actorType,
        UUID supportGrantId,
        String action,
        String resource,
        AuditResult result,
        Map<String, Object> metadata,
        Instant occurredAt,
        String correlationId) {

    public TenantAuditEntry {
        Objects.requireNonNull(tenantId, "tenantId must not be null for tenant audit entries");
        Objects.requireNonNull(actorType, "actorType must not be null");
        if (actorType == ActorType.ANONYMOUS) {
            throw new IllegalArgumentException("audit_logs does not accept ANONYMOUS actorType");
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
