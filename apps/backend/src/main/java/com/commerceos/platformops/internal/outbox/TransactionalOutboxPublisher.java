package com.commerceos.platformops.internal.outbox;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.PlatformOutboxEvent;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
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
 * JDBC implementation of {@link OutboxPublisher}. Uses {@link Propagation#MANDATORY}
 * so outbox rows always participate in the caller's database transaction and never commit
 * orphaned domain events if business persistence fails.
 */
@Service
public class TransactionalOutboxPublisher implements OutboxPublisher {

    private static final int DEFAULT_MAX_ATTEMPTS = 5;

    private final JdbcClient jdbcClient;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final TenantTransactionExecutor tenantTxExecutor;

    public TransactionalOutboxPublisher(
            JdbcClient jdbcClient, JsonMapper jsonMapper, Clock clock, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueueTenant(TenantOutboxEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(event.tenantId());
        UUID rowId = UUID.randomUUID();
        Instant now = clock.instant();
        OffsetDateTime createdAt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime availableAt =
                OffsetDateTime.ofInstant(event.availableAt() != null ? event.availableAt() : now, ZoneOffset.UTC);

        jdbcClient
                .sql(OutboxTable.TENANT.insertSql())
                .param("id", rowId)
                .param("tenantId", event.tenantId())
                .param("eventId", event.eventId())
                .param("aggregateType", event.aggregateType())
                .param("aggregateId", event.aggregateId())
                .param("aggregateVersion", event.aggregateVersion())
                .param("eventType", event.eventType())
                .param("schemaVersion", event.schemaVersion())
                .param("safePayload", serializePayload(event.payload()))
                .param("createdAt", createdAt)
                .param("availableAt", availableAt)
                .param("maxAttempts", event.maxAttempts() != null ? event.maxAttempts() : DEFAULT_MAX_ATTEMPTS)
                .update();

        return rowId;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID enqueuePlatform(PlatformOutboxEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        UUID rowId = UUID.randomUUID();
        Instant now = clock.instant();
        OffsetDateTime createdAt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime availableAt =
                OffsetDateTime.ofInstant(event.availableAt() != null ? event.availableAt() : now, ZoneOffset.UTC);

        jdbcClient
                .sql(OutboxTable.PLATFORM.insertSql())
                .param("id", rowId)
                .param("eventId", event.eventId())
                .param("aggregateType", event.aggregateType())
                .param("aggregateId", event.aggregateId())
                .param("aggregateVersion", event.aggregateVersion())
                .param("eventType", event.eventType())
                .param("schemaVersion", event.schemaVersion())
                .param("safePayload", serializePayload(event.payload()))
                .param("createdAt", createdAt)
                .param("availableAt", availableAt)
                .param("maxAttempts", event.maxAttempts() != null ? event.maxAttempts() : DEFAULT_MAX_ATTEMPTS)
                .update();

        return rowId;
    }

    private String serializePayload(Map<String, Object> payload) {
        return jsonMapper.writeValueAsString(SafeMetadataSanitizer.sanitizeMap(payload));
    }
}
