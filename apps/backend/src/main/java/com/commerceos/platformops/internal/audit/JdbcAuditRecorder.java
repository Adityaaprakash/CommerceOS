package com.commerceos.platformops.internal.audit;

import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Append-only PostgreSQL AuditRecorder implementation writing directly to `audit_logs`
 * and `platform_audit_logs` within the caller's active transaction when present.
 */
@Service
public class JdbcAuditRecorder implements AuditRecorder {

    private static final int MAX_CORRELATION_LENGTH = 128;

    private final JdbcClient jdbcClient;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final TenantTransactionExecutor tenantTxExecutor;

    public JdbcAuditRecorder(
            JdbcClient jdbcClient, JsonMapper jsonMapper, Clock clock, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRED)
    public void recordTenant(TenantAuditEntry entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        Objects.requireNonNull(entry.tenantId(), "tenantId must not be null for tenant audit log");
        tenantTxExecutor.bindCurrentTransactionToTenant(entry.tenantId());

        OffsetDateTime occurredAt = OffsetDateTime.ofInstant(
                entry.occurredAt() != null ? entry.occurredAt() : clock.instant(), ZoneOffset.UTC);

        jdbcClient
                .sql("""
                        INSERT INTO public.audit_logs (
                            id,
                            tenant_id,
                            actor_id,
                            actor_type,
                            support_grant_id,
                            action,
                            resource,
                            result,
                            safe_diff,
                            occurred_at,
                            correlation_id
                        ) VALUES (
                            :id,
                            :tenantId,
                            :actorId,
                            :actorType,
                            :supportGrantId,
                            :action,
                            :resource,
                            :result,
                            CAST(:safeDiff AS jsonb),
                            :occurredAt,
                            :correlationId
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", entry.tenantId())
                .param("actorId", entry.actorId())
                .param("actorType", entry.actorType().name())
                .param("supportGrantId", entry.supportGrantId())
                .param("action", entry.action())
                .param("resource", entry.resource())
                .param("result", entry.result().name())
                .param("safeDiff", serializeMetadata(entry.metadata()))
                .param("occurredAt", occurredAt)
                .param("correlationId", sanitizeCorrelationId(entry.correlationId()))
                .update();
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRED)
    public void recordPlatform(PlatformAuditEntry entry) {
        Objects.requireNonNull(entry, "entry must not be null");

        OffsetDateTime occurredAt = OffsetDateTime.ofInstant(
                entry.occurredAt() != null ? entry.occurredAt() : clock.instant(), ZoneOffset.UTC);

        jdbcClient
                .sql("""
                        INSERT INTO public.platform_audit_logs (
                            id,
                            actor_id,
                            actor_type,
                            action,
                            resource,
                            target_tenant_id,
                            result,
                            safe_diff,
                            occurred_at,
                            correlation_id
                        ) VALUES (
                            :id,
                            :actorId,
                            :actorType,
                            :action,
                            :resource,
                            :targetTenantId,
                            :result,
                            CAST(:safeDiff AS jsonb),
                            :occurredAt,
                            :correlationId
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("actorId", entry.actorId())
                .param("actorType", entry.actorType().name())
                .param("action", entry.action())
                .param("resource", entry.resource())
                .param("targetTenantId", entry.targetTenantId())
                .param("result", entry.result().name())
                .param("safeDiff", serializeMetadata(entry.metadata()))
                .param("occurredAt", occurredAt)
                .param("correlationId", sanitizeCorrelationId(entry.correlationId()))
                .update();
    }

    private String serializeMetadata(Map<String, Object> metadata) {
        Map<String, Object> sanitized = SafeMetadataSanitizer.sanitizeMap(metadata);
        return jsonMapper.writeValueAsString(sanitized);
    }

    private static String sanitizeCorrelationId(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            return null;
        }
        return SafeMetadataSanitizer.sanitizeSummary(correlationId, MAX_CORRELATION_LENGTH);
    }
}
