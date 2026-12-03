package com.commerceos.customers.internal.persistence;

import com.commerceos.customers.domain.PrivacyDecision;
import com.commerceos.customers.domain.PrivacyRequestRecord;
import com.commerceos.customers.domain.PrivacyRequestStatus;
import com.commerceos.customers.domain.PrivacyRequestType;
import com.commerceos.customers.domain.PrivacyVerificationMethod;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDBC repository for tenant-scoped DPDP {@code privacy_requests} protected by {@code FORCE RLS}.
 */
@Repository
public class PrivacyRequestJdbcRepository {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public PrivacyRequestJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public Optional<PrivacyRequestRecord> findByOperationKey(UUID tenantId, String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + " WHERE tenant_id = :tenantId AND operation_key = :operationKey")
                .param("tenantId", tenantId)
                .param("operationKey", operationKey)
                .query(this::mapRow)
                .optional();
    }

    public boolean hasActiveRequestOfType(UUID tenantId, UUID customerId, PrivacyRequestType type) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM public.privacy_requests
                            WHERE tenant_id = :tenantId
                              AND customer_id = :customerId
                              AND type = :type
                              AND status IN ('REQUESTED', 'VERIFIED', 'PROCESSING')
                        )
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("type", type.name())
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public Optional<PrivacyRequestRecord> findById(UUID tenantId, UUID requestId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + " WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", requestId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<PrivacyRequestRecord> lockById(UUID tenantId, UUID requestId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + " WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", requestId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<PrivacyRequestRecord> findByIdAndCustomer(UUID tenantId, UUID customerId, UUID requestId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + " WHERE tenant_id = :tenantId AND customer_id = :customerId AND id = :id")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("id", requestId)
                .query(this::mapRow)
                .optional();
    }

    public List<PrivacyRequestRecord> listByCustomer(
            UUID tenantId, UUID customerId, DecodedCursor cursor, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + """
                         WHERE tenant_id = :tenantId
                           AND customer_id = :customerId
                           AND (
                               CAST(:cursorTs AS timestamptz) IS NULL
                               OR (created_at, id) < (CAST(:cursorTs AS timestamptz), CAST(:cursorId AS uuid))
                           )
                         ORDER BY created_at DESC, id DESC
                         LIMIT :limitPlusOne
                         """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("cursorTs", cursor == null ? null : toUtcOffset(cursor.timestamp()))
                .param("cursorId", cursor == null ? null : cursor.id())
                .param("limitPlusOne", limitPlusOne)
                .query(this::mapRow)
                .list();
    }

    public List<PrivacyRequestRecord> listByCustomerAll(UUID tenantId, UUID customerId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(
                        baseSelect()
                                + " WHERE tenant_id = :tenantId AND customer_id = :customerId ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .query(this::mapRow)
                .list();
    }

    public List<PrivacyRequestRecord> listByTenant(
            UUID tenantId, PrivacyRequestStatus statusFilter, DecodedCursor cursor, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(baseSelect() + """
                         WHERE tenant_id = :tenantId
                           AND (CAST(:statusFilter AS varchar) IS NULL OR status = CAST(:statusFilter AS varchar))
                           AND (
                               CAST(:cursorTs AS timestamptz) IS NULL
                               OR (created_at, id) < (CAST(:cursorTs AS timestamptz), CAST(:cursorId AS uuid))
                           )
                         ORDER BY created_at DESC, id DESC
                         LIMIT :limitPlusOne
                         """)
                .param("tenantId", tenantId)
                .param("statusFilter", statusFilter != null ? statusFilter.name() : null)
                .param("cursorTs", cursor == null ? null : toUtcOffset(cursor.timestamp()))
                .param("cursorId", cursor == null ? null : cursor.id())
                .param("limitPlusOne", limitPlusOne)
                .query(this::mapRow)
                .list();
    }

    public Optional<PrivacyRequestRecord> insertIfAbsentByOperationKey(PrivacyRequestRecord record) {
        tenantTxExecutor.bindCurrentTransactionToTenant(record.tenantId());
        String detailsJson =
                record.requestedDetails() == null ? null : jsonMapper.writeValueAsString(record.requestedDetails());
        String propagationJson =
                record.propagationSummary() == null ? null : jsonMapper.writeValueAsString(record.propagationSummary());
        return jdbcClient
                .sql("""
                        INSERT INTO public.privacy_requests (
                            id, tenant_id, customer_id, shopper_identity_id, requester_email, requester_ref_hash,
                            type, status, verification_method, operation_key, request_hash,
                            requested_details, due_at, decision, decision_reason, processed_by,
                            export_object_key, export_expires_at, propagation_summary,
                            verified_at, processing_started_at, completed_at, rejected_at,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :customerId, :shopperIdentityId, :requesterEmail, :requesterRefHash,
                            :type, :status, :verificationMethod, :operationKey, :requestHash,
                            CAST(:requestedDetails AS jsonb), :dueAt, :decision, :decisionReason, :processedBy,
                            :exportObjectKey, :exportExpiresAt, CAST(:propagationSummary AS jsonb),
                            :verifiedAt, :processingStartedAt, :completedAt, :rejectedAt,
                            :version, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, operation_key) DO NOTHING
                        RETURNING id, tenant_id, customer_id, shopper_identity_id, requester_email, requester_ref_hash,
                                  type, status, verification_method, operation_key, request_hash,
                                  requested_details::text AS requested_details_json, due_at,
                                  decision, decision_reason, processed_by,
                                  export_object_key, export_expires_at, propagation_summary::text AS propagation_json,
                                  verified_at, processing_started_at, completed_at, rejected_at,
                                  version, created_at, updated_at
                        """)
                .param("id", record.id())
                .param("tenantId", record.tenantId())
                .param("customerId", record.customerId())
                .param("shopperIdentityId", record.shopperIdentityId())
                .param("requesterEmail", record.requesterEmail())
                .param("requesterRefHash", record.requesterRefHash())
                .param("type", record.type().name())
                .param("status", record.status().name())
                .param("verificationMethod", record.verificationMethod().name())
                .param("operationKey", record.operationKey())
                .param("requestHash", record.requestHash())
                .param("requestedDetails", detailsJson)
                .param("dueAt", toUtcOffset(record.dueAt()))
                .param("decision", record.decision() != null ? record.decision().name() : null)
                .param("decisionReason", record.decisionReason())
                .param("processedBy", record.processedBy())
                .param("exportObjectKey", record.exportObjectKey())
                .param("exportExpiresAt", toUtcOffset(record.exportExpiresAt()))
                .param("propagationSummary", propagationJson)
                .param("verifiedAt", toUtcOffset(record.verifiedAt()))
                .param("processingStartedAt", toUtcOffset(record.processingStartedAt()))
                .param("completedAt", toUtcOffset(record.completedAt()))
                .param("rejectedAt", toUtcOffset(record.rejectedAt()))
                .param("version", record.version())
                .param("createdAt", toUtcOffset(record.createdAt()))
                .param("updatedAt", toUtcOffset(record.updatedAt()))
                .query(this::mapRow)
                .optional();
    }

    public int markCompleted(
            UUID tenantId,
            UUID requestId,
            PrivacyDecision decision,
            String decisionReason,
            String processedBy,
            String exportObjectKey,
            Instant exportExpiresAt,
            Map<String, Object> propagationSummary,
            boolean scrubEmailAndDetails,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String propagationJson = propagationSummary == null ? null : jsonMapper.writeValueAsString(propagationSummary);
        return jdbcClient
                .sql("""
                        UPDATE public.privacy_requests
                        SET status = 'COMPLETED',
                            decision = :decision,
                            decision_reason = :decisionReason,
                            processed_by = :processedBy,
                            export_object_key = :exportObjectKey,
                            export_expires_at = :exportExpiresAt,
                            propagation_summary = CAST(:propagationSummary AS jsonb),
                            processing_started_at = COALESCE(processing_started_at, :now),
                            completed_at = :now,
                            requester_email = CASE WHEN :scrub THEN NULL ELSE requester_email END,
                            requested_details = CASE WHEN :scrub THEN NULL ELSE requested_details END,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status IN ('REQUESTED', 'VERIFIED', 'PROCESSING')
                        """)
                .param("tenantId", tenantId)
                .param("id", requestId)
                .param("decision", decision.name())
                .param("decisionReason", decisionReason)
                .param("processedBy", processedBy)
                .param("exportObjectKey", exportObjectKey)
                .param("exportExpiresAt", toUtcOffset(exportExpiresAt))
                .param("propagationSummary", propagationJson)
                .param("scrub", scrubEmailAndDetails)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int markRejected(UUID tenantId, UUID requestId, String decisionReason, String processedBy, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.privacy_requests
                        SET status = 'REJECTED',
                            decision = 'REJECTED',
                            decision_reason = :decisionReason,
                            processed_by = :processedBy,
                            processing_started_at = COALESCE(processing_started_at, :now),
                            rejected_at = :now,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status IN ('REQUESTED', 'VERIFIED', 'PROCESSING')
                        """)
                .param("tenantId", tenantId)
                .param("id", requestId)
                .param("decisionReason", decisionReason)
                .param("processedBy", processedBy)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int scrubPiiAcrossCustomerRequests(UUID tenantId, UUID customerId, String scrubSalt, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.privacy_requests
                        SET requester_email = NULL,
                            requested_details = NULL,
                            request_hash = encode(
                                sha256(('erased|' || tenant_id::text || '|' || id::text
                                    || '|' || :scrubSalt)::bytea),
                                'hex'),
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND customer_id = :customerId
                          AND (
                                requester_email IS NOT NULL
                                OR requested_details IS NOT NULL
                                OR request_hash <> encode(
                                    sha256(('erased|' || tenant_id::text || '|' || id::text
                                        || '|' || :scrubSalt)::bytea),
                                    'hex')
                              )
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerId)
                .param("scrubSalt", scrubSalt)
                .param("now", toUtcOffset(now))
                .update();
    }

    private static String baseSelect() {
        return """
                SELECT id, tenant_id, customer_id, shopper_identity_id, requester_email, requester_ref_hash,
                       type, status, verification_method, operation_key, request_hash,
                       requested_details::text AS requested_details_json, due_at,
                       decision, decision_reason, processed_by,
                       export_object_key, export_expires_at, propagation_summary::text AS propagation_json,
                       verified_at, processing_started_at, completed_at, rejected_at,
                       version, created_at, updated_at
                FROM public.privacy_requests
                """;
    }

    private PrivacyRequestRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        String detailsJson = rs.getString("requested_details_json");
        Map<String, Object> details =
                detailsJson == null || detailsJson.isBlank() ? null : jsonMapper.readValue(detailsJson, MAP_TYPE);
        String propJson = rs.getString("propagation_json");
        Map<String, Object> propagation =
                propJson == null || propJson.isBlank() ? null : jsonMapper.readValue(propJson, MAP_TYPE);
        String rawDecision = rs.getString("decision");
        return new PrivacyRequestRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getObject("shopper_identity_id", UUID.class),
                rs.getString("requester_email"),
                rs.getString("requester_ref_hash"),
                PrivacyRequestType.valueOf(rs.getString("type")),
                PrivacyRequestStatus.valueOf(rs.getString("status")),
                PrivacyVerificationMethod.valueOf(rs.getString("verification_method")),
                rs.getString("operation_key"),
                rs.getString("request_hash"),
                details,
                toInstant(rs.getObject("due_at", OffsetDateTime.class)),
                rawDecision != null ? PrivacyDecision.valueOf(rawDecision) : null,
                rs.getString("decision_reason"),
                rs.getString("processed_by"),
                rs.getString("export_object_key"),
                toInstant(rs.getObject("export_expires_at", OffsetDateTime.class)),
                propagation,
                toInstant(rs.getObject("verified_at", OffsetDateTime.class)),
                toInstant(rs.getObject("processing_started_at", OffsetDateTime.class)),
                toInstant(rs.getObject("completed_at", OffsetDateTime.class)),
                toInstant(rs.getObject("rejected_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
