package com.commerceos.payments.internal.persistence;

import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionSource;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Parameterized JDBC repository for durable {@code public.cod_collections} ledger records under
 * {@code FORCE ROW LEVEL SECURITY} and composite {@code (tenant_id, order_id, payment_method)}
 * integrity constraints.
 */
@Repository
public class CodCollectionJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, order_id, expected_amount_paise, collected_amount_paise, currency, status,
            collection_source, collection_evidence, collected_at, collected_by, remittance_ref,
            reconciled_at, reconciled_by, failure_reason, return_reason, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CodCollectionJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record InsertOutcome(boolean inserted, CodCollection collection) {}

    public Instant dbClockNow(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT clock_timestamp()")
                .query((rs, rowNum) -> rs.getObject(1, OffsetDateTime.class).toInstant())
                .single();
    }

    public InsertOutcome insertDueIfAbsent(CodCollection collection) {
        Objects.requireNonNull(collection, "collection must not be null");
        if (collection.status() != CodCollectionStatus.DUE) {
            throw new IllegalArgumentException("insertDueIfAbsent requires DUE status");
        }
        tenantTxExecutor.bindCurrentTransactionToTenant(collection.tenantId());
        Optional<CodCollection> inserted = jdbcClient
                .sql("INSERT INTO public.cod_collections ("
                        + COLUMNS
                        + ") VALUES ("
                        + ":id, :tenantId, :orderId, :expectedAmountPaise, NULL, :currency, 'DUE', "
                        + "NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, :version, :createdAt, :updatedAt"
                        + ") ON CONFLICT (tenant_id, order_id) DO NOTHING RETURNING "
                        + COLUMNS)
                .param("id", collection.id())
                .param("tenantId", collection.tenantId())
                .param("orderId", collection.orderId())
                .param("expectedAmountPaise", collection.expectedAmountPaise())
                .param("currency", collection.currency())
                .param("version", collection.version())
                .param("createdAt", utc(collection.createdAt()))
                .param("updatedAt", utc(collection.updatedAt()))
                .query(this::mapRow)
                .optional();
        if (inserted.isPresent()) {
            return new InsertOutcome(true, inserted.get());
        }
        CodCollection existing = lockByOrderIdForUpdate(collection.tenantId(), collection.orderId())
                .orElseThrow(() -> new IllegalStateException(
                        "Duplicate COD collection conflict but row not visible for order " + collection.orderId()));
        return new InsertOutcome(false, existing);
    }

    public Optional<CodCollection> findById(UUID tenantId, UUID collectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.cod_collections WHERE tenant_id = :tid AND id = :id")
                .param("tid", tenantId)
                .param("id", collectionId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CodCollection> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.cod_collections WHERE tenant_id = :tid AND order_id = :oid")
                .param("tid", tenantId)
                .param("oid", orderId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CodCollection> lockByIdForUpdate(UUID tenantId, UUID collectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT "
                        + COLUMNS
                        + " FROM public.cod_collections WHERE tenant_id = :tid AND id = :id FOR UPDATE")
                .param("tid", tenantId)
                .param("id", collectionId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<CodCollection> lockByOrderIdForUpdate(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT "
                        + COLUMNS
                        + " FROM public.cod_collections WHERE tenant_id = :tid AND order_id = :oid FOR UPDATE")
                .param("tid", tenantId)
                .param("oid", orderId)
                .query(this::mapRow)
                .optional();
    }

    public int updateLifecycleState(CodCollection updated, long expectedVersion) {
        Objects.requireNonNull(updated, "updated collection must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.cod_collections
                        SET collected_amount_paise = :collectedAmountPaise,
                            status = :status,
                            collection_source = :collectionSource,
                            collection_evidence = :collectionEvidence,
                            collected_at = :collectedAt,
                            collected_by = :collectedBy,
                            remittance_ref = :remittanceRef,
                            reconciled_at = :reconciledAt,
                            reconciled_by = :reconciledBy,
                            failure_reason = :failureReason,
                            return_reason = :returnReason,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("collectedAmountPaise", updated.collectedAmountPaise())
                .param("status", updated.status().name())
                .param(
                        "collectionSource",
                        updated.collectionSource() == null
                                ? null
                                : updated.collectionSource().name())
                .param("collectionEvidence", updated.collectionEvidence())
                .param("collectedAt", utc(updated.collectedAt()))
                .param("collectedBy", updated.collectedBy())
                .param("remittanceRef", updated.remittanceRef())
                .param("reconciledAt", utc(updated.reconciledAt()))
                .param("reconciledBy", updated.reconciledBy())
                .param("failureReason", updated.failureReason())
                .param("returnReason", updated.returnReason())
                .param("updatedAt", utc(updated.updatedAt()))
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public List<CodCollection> listByTenant(
            UUID tenantId, CodCollectionStatus status, Instant cursorCreatedAt, UUID cursorId, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + """
                          FROM public.cod_collections
                          WHERE tenant_id = :tid
                            AND (CAST(:status AS varchar) IS NULL OR status = :status)
                            AND (
                                CAST(:cursorCreatedAt AS timestamptz) IS NULL
                                OR (created_at, id) < (:cursorCreatedAt, CAST(:cursorId AS uuid))
                            )
                          ORDER BY created_at DESC, id DESC
                          LIMIT :limit
                          """)
                .param("tid", tenantId)
                .param("status", status == null ? null : status.name())
                .param("cursorCreatedAt", utc(cursorCreatedAt))
                .param("cursorId", cursorId)
                .param("limit", limitPlusOne)
                .query(this::mapRow)
                .list();
    }

    private CodCollection mapRow(ResultSet rs, int rowNum) throws SQLException {
        String rawSource = rs.getString("collection_source");
        return new CodCollection(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getLong("expected_amount_paise"),
                rs.getObject("collected_amount_paise", Long.class),
                rs.getString("currency").trim(),
                CodCollectionStatus.valueOf(rs.getString("status")),
                rawSource == null ? null : CodCollectionSource.valueOf(rawSource),
                rs.getString("collection_evidence"),
                instant(rs, "collected_at"),
                rs.getString("collected_by"),
                rs.getString("remittance_ref"),
                instant(rs, "reconciled_at"),
                rs.getString("reconciled_by"),
                rs.getString("failure_reason"),
                rs.getString("return_reason"),
                rs.getLong("version"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static OffsetDateTime utc(Instant ts) {
        return ts == null ? null : OffsetDateTime.ofInstant(ts, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        OffsetDateTime odt = rs.getObject(col, OffsetDateTime.class);
        return odt == null ? null : odt.toInstant();
    }

    public List<CodCollection> listCollectedForAnalyticsBackfill(
            UUID tenantId, Instant cursorUpdatedAt, UUID cursorId, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.cod_collections"
                        + " WHERE tenant_id = :tid"
                        + " AND status IN ('COLLECTED', 'RECONCILED')"
                        + " AND (CAST(:cursorUpdatedAt AS timestamptz) IS NULL"
                        + "   OR (updated_at, id) > (:cursorUpdatedAt, CAST(:cursorId AS uuid)))"
                        + " ORDER BY updated_at ASC, id ASC"
                        + " LIMIT :limit")
                .param("tid", tenantId)
                .param("cursorUpdatedAt", utc(cursorUpdatedAt))
                .param("cursorId", cursorId)
                .param("limit", limit)
                .query(this::mapRow)
                .list();
    }
}
