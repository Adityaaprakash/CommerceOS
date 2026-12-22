package com.commerceos.orders.internal.persistence;

import com.commerceos.orders.domain.ReturnItem;
import com.commerceos.orders.domain.ReturnReason;
import com.commerceos.orders.domain.ReturnRequest;
import com.commerceos.orders.domain.ReturnRequestStatus;
import com.commerceos.orders.domain.ReturnResolution;
import com.commerceos.orders.domain.ReturnResolutionObligation;
import com.commerceos.orders.domain.ReturnResolutionObligationStatus;
import com.commerceos.shared.audit.ActorType;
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

/** JDBC persistence for the return evidence, receipt and inspection quantity ledgers. */
@Repository
public class ReturnRequestJdbcRepository {
    private static final String REQUEST_COLUMNS = """
            id, tenant_id, order_id, requester_type, requester_id, reason, requested_resolution, status,
            policy_snapshot::text AS policy_snapshot_json, review_reason, reviewed_by, reviewed_at, received_by,
            received_at, resolution_reference, idempotency_reference, version, created_at, updated_at
            """;
    private static final String ITEM_COLUMNS = """
            id, tenant_id, return_request_id, order_id, order_item_id, shipment_id, requested_qty, approved_qty,
            received_qty, inspected_qty, restock_qty, quarantine_qty, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public record ReturnEvidenceRecord(
            UUID id,
            UUID tenantId,
            UUID returnRequestId,
            String objectKey,
            String quarantineKey,
            UUID uploadId,
            String expectedContentType,
            long expectedSizeBytes,
            String sha256,
            String contentType,
            String status,
            String uploadedBy) {}

    public record ReturnEvidenceSummary(
            UUID id, String contentType, long sizeBytes, String status, Instant createdAt) {}

    public ReturnRequestJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insert(ReturnRequest request, List<ReturnItem> items) {
        tenantTxExecutor.bindCurrentTransactionToTenant(request.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.return_requests (
                            id, tenant_id, order_id, requester_type, requester_id, reason, requested_resolution, status,
                            policy_snapshot, review_reason, reviewed_by, reviewed_at, received_by, received_at,
                            resolution_reference, idempotency_reference, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :requesterType, :requesterId, :reason, :resolution, :status,
                            cast(:policySnapshot as jsonb), :reviewReason, :reviewedBy, :reviewedAt, :receivedBy,
                            :receivedAt,
                            :resolutionReference, :idempotencyReference, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", request.id())
                .param("tenantId", request.tenantId())
                .param("orderId", request.orderId())
                .param("requesterType", request.requesterType().name())
                .param("requesterId", request.requesterId())
                .param("reason", request.reason().name())
                .param("resolution", request.requestedResolution().name())
                .param("status", request.status().name())
                .param("policySnapshot", request.policySnapshotJson())
                .param("reviewReason", request.reviewReason())
                .param("reviewedBy", request.reviewedBy())
                .param("reviewedAt", utc(request.reviewedAt()))
                .param("receivedBy", request.receivedBy())
                .param("receivedAt", utc(request.receivedAt()))
                .param("resolutionReference", request.resolutionReference())
                .param("idempotencyReference", request.idempotencyReference())
                .param("version", request.version())
                .param("createdAt", utc(request.createdAt()))
                .param("updatedAt", utc(request.updatedAt()))
                .update();
        for (ReturnItem item : items) {
            insertItem(item);
        }
    }

    public Optional<ReturnRequest> findById(UUID tenantId, UUID requestId) {
        return findRequest(tenantId, requestId, "");
    }

    public Optional<ReturnRequest> lockByIdForUpdate(UUID tenantId, UUID requestId) {
        return findRequest(tenantId, requestId, " FOR UPDATE");
    }

    public List<ReturnRequest> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + REQUEST_COLUMNS + " FROM public.return_requests WHERE tenant_id = :tenantId"
                        + " AND order_id = :orderId ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapRequest)
                .list();
    }

    public Optional<ReturnRequest> findByIdempotency(UUID tenantId, UUID orderId, String idempotencyReference) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + REQUEST_COLUMNS + " FROM public.return_requests WHERE tenant_id = :tenantId"
                        + " AND order_id = :orderId AND idempotency_reference = :idempotencyReference")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("idempotencyReference", idempotencyReference)
                .query(this::mapRequest)
                .optional();
    }

    public List<ReturnRequest> findByTenant(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + REQUEST_COLUMNS + " FROM public.return_requests WHERE tenant_id = :tenantId"
                        + " ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .query(this::mapRequest)
                .list();
    }

    public List<ReturnItem> findItems(UUID tenantId, UUID requestId) {
        return findItems(tenantId, requestId, "");
    }

    public List<ReturnItem> lockItemsForUpdate(UUID tenantId, UUID requestId) {
        return findItems(tenantId, requestId, " FOR UPDATE");
    }

    public int committedOrdinaryReturnQuantity(UUID tenantId, UUID orderItemId) {
        return sumCommittedQuantity(tenantId, orderItemId, false);
    }

    public int committedRtoReturnQuantity(UUID tenantId, UUID orderItemId) {
        return sumCommittedQuantity(tenantId, orderItemId, true);
    }

    private int sumCommittedQuantity(UUID tenantId, UUID orderItemId, boolean rtoOnly) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer count = jdbcClient
                .sql("""
                        SELECT COALESCE(sum(ri.requested_qty), 0)
                        FROM public.return_items ri
                        JOIN public.return_requests rr ON rr.tenant_id = ri.tenant_id AND rr.id = ri.return_request_id
                        WHERE ri.tenant_id = :tenantId AND ri.order_item_id = :orderItemId
                          AND ((:rtoOnly = true AND ri.shipment_id IS NOT NULL)
                               OR (:rtoOnly = false AND ri.shipment_id IS NULL))
                          AND rr.status NOT IN ('REJECTED', 'WITHDRAWN')
                        """)
                .param("tenantId", tenantId)
                .param("orderItemId", orderItemId)
                .param("rtoOnly", rtoOnly)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    public void review(
            UUID tenantId, UUID requestId, ReturnRequestStatus status, String reviewer, String reason, Instant now) {
        updateRequest(tenantId, requestId, status, reviewer, reason, null, null, null, now);
    }

    public void markReceived(UUID tenantId, UUID requestId, String receivedBy, Instant now) {
        updateRequest(tenantId, requestId, ReturnRequestStatus.RECEIVED, null, null, receivedBy, now, null, now);
    }

    public void markResolutionPending(UUID tenantId, UUID requestId, String resolutionReference, Instant now) {
        updateRequest(
                tenantId,
                requestId,
                ReturnRequestStatus.RESOLUTION_PENDING,
                null,
                null,
                null,
                null,
                resolutionReference,
                now);
    }

    public void markResolved(UUID tenantId, UUID requestId, String resolutionReference, Instant now) {
        updateRequest(
                tenantId, requestId, ReturnRequestStatus.RESOLVED, null, null, null, null, resolutionReference, now);
    }

    public int restoreResolutionPending(UUID tenantId, UUID requestId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.return_requests
                        SET status = 'RESOLUTION_PENDING',
                            resolution_reference = :resolutionReference,
                            version = version + 1,
                            updated_at = GREATEST(created_at, updated_at, :updatedAt)
                        WHERE tenant_id = :tenantId
                          AND id = :requestId
                          AND status = 'RESOLVED'
                        """)
                .param("tenantId", tenantId)
                .param("requestId", requestId)
                .param("resolutionReference", "return:" + requestId)
                .param("updatedAt", utc(now))
                .update();
    }

    public void withdraw(UUID tenantId, UUID requestId, Instant now) {
        updateRequest(tenantId, requestId, ReturnRequestStatus.WITHDRAWN, null, null, null, null, null, now);
    }

    public void approveItems(UUID tenantId, UUID requestId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("""
                        UPDATE public.return_items
                        SET approved_qty = requested_qty, version = version + 1, updated_at = :updatedAt
                        WHERE tenant_id = :tenantId AND return_request_id = :requestId
                        """)
                .param("tenantId", tenantId)
                .param("requestId", requestId)
                .param("updatedAt", utc(now))
                .update();
    }

    public boolean insertReceipt(
            UUID receiptId,
            UUID tenantId,
            UUID requestId,
            UUID returnItemId,
            UUID stockLocationId,
            int quantity,
            String operationKey,
            String actorId,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                        .sql("""
                        INSERT INTO public.return_receipts (
                            id, tenant_id, return_request_id, return_item_id, stock_location_id, quantity,
                            operation_key,
                            received_by, received_at, created_at
                        ) VALUES (
                            :id, :tenantId, :requestId, :returnItemId, :locationId, :quantity, :operationKey,
                            :actorId, :receivedAt, :createdAt
                        ) ON CONFLICT (tenant_id, operation_key) DO NOTHING
                        """)
                        .param("id", receiptId)
                        .param("tenantId", tenantId)
                        .param("requestId", requestId)
                        .param("returnItemId", returnItemId)
                        .param("locationId", stockLocationId)
                        .param("quantity", quantity)
                        .param("operationKey", operationKey)
                        .param("actorId", actorId)
                        .param("receivedAt", utc(now))
                        .param("createdAt", utc(now))
                        .update()
                == 1;
    }

    public void addReceivedQuantity(UUID tenantId, UUID itemId, int quantity, Instant now) {
        conditionalItemQuantityUpdate(tenantId, itemId, "received_qty", quantity, "approved_qty", now);
    }

    public boolean receiptOperationMatches(
            UUID tenantId, UUID requestId, UUID returnItemId, UUID locationId, int quantity, String operationKey) {
        return operationMatches(
                tenantId, "return_receipts", requestId, returnItemId, locationId, quantity, null, operationKey);
    }

    public boolean addInspection(
            UUID inspectionId,
            UUID tenantId,
            UUID requestId,
            UUID returnItemId,
            UUID stockLocationId,
            int restockQty,
            int quarantineQty,
            String reason,
            String operationKey,
            String actorId,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                        .sql("""
                        INSERT INTO public.return_inspections (
                            id, tenant_id, return_request_id, return_item_id, stock_location_id, restock_qty,
                            quarantine_qty,
                            reason, operation_key, inspected_by, inspected_at, created_at
                        ) VALUES (
                            :id, :tenantId, :requestId, :returnItemId, :locationId, :restockQty, :quarantineQty,
                            :reason, :operationKey, :actorId, :inspectedAt, :createdAt
                        ) ON CONFLICT (tenant_id, operation_key) DO NOTHING
                        """)
                        .param("id", inspectionId)
                        .param("tenantId", tenantId)
                        .param("requestId", requestId)
                        .param("returnItemId", returnItemId)
                        .param("locationId", stockLocationId)
                        .param("restockQty", restockQty)
                        .param("quarantineQty", quarantineQty)
                        .param("reason", reason)
                        .param("operationKey", operationKey)
                        .param("actorId", actorId)
                        .param("inspectedAt", utc(now))
                        .param("createdAt", utc(now))
                        .update()
                == 1;
    }

    public void addInspectedQuantity(
            UUID tenantId, UUID itemId, int quantity, int restockQty, int quarantineQty, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int rows = jdbcClient
                .sql("""
                        UPDATE public.return_items
                        SET inspected_qty = inspected_qty + :quantity,
                            restock_qty = restock_qty + :restockQty,
                            quarantine_qty = quarantine_qty + :quarantineQty,
                            version = version + 1, updated_at = :updatedAt
                        WHERE tenant_id = :tenantId AND id = :itemId
                          AND inspected_qty + :quantity <= received_qty
                        """)
                .param("tenantId", tenantId)
                .param("itemId", itemId)
                .param("quantity", quantity)
                .param("restockQty", restockQty)
                .param("quarantineQty", quarantineQty)
                .param("updatedAt", utc(now))
                .update();
        if (rows != 1) {
            throw new IllegalStateException("Return inspection quantity is no longer eligible.");
        }
    }

    public boolean inspectionOperationMatches(
            UUID tenantId,
            UUID requestId,
            UUID returnItemId,
            UUID locationId,
            int restockQty,
            int quarantineQty,
            String operationKey) {
        return operationMatches(
                tenantId,
                "return_inspections",
                requestId,
                returnItemId,
                locationId,
                restockQty,
                quarantineQty,
                operationKey);
    }

    /** Inserts one pending exchange/refund entitlement per finalized return item; retries are harmless. */
    public boolean insertResolutionObligation(
            UUID tenantId,
            UUID requestId,
            UUID returnItemId,
            UUID orderId,
            UUID orderItemId,
            String requestedResolution,
            String operationKey,
            String resolutionSnapshotJson,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                        .sql("""
                                INSERT INTO public.return_resolution_obligations (
                                    id, tenant_id, return_request_id, return_item_id, order_id, order_item_id,
                                    requested_resolution, status, operation_key, resolution_snapshot, created_at,
                                    updated_at
                                ) VALUES (
                                    :id, :tenantId, :requestId, :returnItemId, :orderId, :orderItemId,
                                    :requestedResolution, 'PENDING', :operationKey, cast(:snapshot as jsonb),
                                    :createdAt, :updatedAt
                                ) ON CONFLICT (tenant_id, return_item_id) DO NOTHING
                                """)
                        .param("id", UUID.randomUUID())
                        .param("tenantId", tenantId)
                        .param("requestId", requestId)
                        .param("returnItemId", returnItemId)
                        .param("orderId", orderId)
                        .param("orderItemId", orderItemId)
                        .param("requestedResolution", requestedResolution)
                        .param("operationKey", operationKey)
                        .param("snapshot", resolutionSnapshotJson)
                        .param("createdAt", utc(now))
                        .param("updatedAt", utc(now))
                        .update()
                == 1;
    }

    public Optional<ReturnResolutionObligation> lockObligationByReturnItemIdForUpdate(
            UUID tenantId, UUID returnItemId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, return_request_id, return_item_id, order_id, order_item_id,
                               requested_resolution, status, operation_key,
                               resolution_snapshot::text AS resolution_snapshot_json,
                               resolved_reference_id, resolved_at, created_at, updated_at
                        FROM public.return_resolution_obligations
                        WHERE tenant_id = :tenantId AND return_item_id = :returnItemId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("returnItemId", returnItemId)
                .query(this::mapObligation)
                .optional();
    }

    public Optional<ReturnResolutionObligation> lockObligationByIdForUpdate(UUID tenantId, UUID obligationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, return_request_id, return_item_id, order_id, order_item_id,
                               requested_resolution, status, operation_key,
                               resolution_snapshot::text AS resolution_snapshot_json,
                               resolved_reference_id, resolved_at, created_at, updated_at
                        FROM public.return_resolution_obligations
                        WHERE tenant_id = :tenantId AND id = :obligationId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("obligationId", obligationId)
                .query(this::mapObligation)
                .optional();
    }

    public List<ReturnResolutionObligation> findObligationsByRequestId(UUID tenantId, UUID requestId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, return_request_id, return_item_id, order_id, order_item_id,
                               requested_resolution, status, operation_key,
                               resolution_snapshot::text AS resolution_snapshot_json,
                               resolved_reference_id, resolved_at, created_at, updated_at
                        FROM public.return_resolution_obligations
                        WHERE tenant_id = :tenantId AND return_request_id = :requestId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("requestId", requestId)
                .query(this::mapObligation)
                .list();
    }

    public List<ReturnResolutionObligation> findObligationsByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, return_request_id, return_item_id, order_id, order_item_id,
                               requested_resolution, status, operation_key,
                               resolution_snapshot::text AS resolution_snapshot_json,
                               resolved_reference_id, resolved_at, created_at, updated_at
                        FROM public.return_resolution_obligations
                        WHERE tenant_id = :tenantId AND order_id = :orderId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapObligation)
                .list();
    }

    public int updateObligationStatus(
            UUID tenantId,
            UUID obligationId,
            ReturnResolutionObligationStatus expectedFromStatus,
            ReturnResolutionObligationStatus nextStatus,
            UUID resolvedReferenceId,
            Instant resolvedAt,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.return_resolution_obligations
                        SET status = :nextStatus,
                            resolved_reference_id = :resolvedReferenceId,
                            resolved_at = :resolvedAt,
                            updated_at = GREATEST(created_at, updated_at, :updatedAt)
                        WHERE tenant_id = :tenantId
                          AND id = :obligationId
                          AND status = :expectedFromStatus
                        """)
                .param("tenantId", tenantId)
                .param("obligationId", obligationId)
                .param("expectedFromStatus", expectedFromStatus.name())
                .param("nextStatus", nextStatus.name())
                .param("resolvedReferenceId", resolvedReferenceId)
                .param("resolvedAt", utc(resolvedAt))
                .param("updatedAt", utc(now))
                .update();
    }

    public void insertEvidence(ReturnEvidenceRecord evidence, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(evidence.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.return_evidence (
                            id, tenant_id, return_request_id, object_key, sha256, content_type, status, uploaded_by,
                            created_at, upload_id, quarantine_key, expected_content_type, expected_size_bytes
                        ) VALUES (
                            :id, :tenantId, :requestId, :objectKey, :sha256, :contentType, :status, :uploadedBy,
                            :createdAt, :uploadId, :quarantineKey, :expectedContentType, :expectedSizeBytes
                        )
                        """)
                .param("id", evidence.id())
                .param("tenantId", evidence.tenantId())
                .param("requestId", evidence.returnRequestId())
                .param("objectKey", evidence.objectKey())
                .param("sha256", evidence.sha256())
                .param("contentType", evidence.contentType())
                .param("status", evidence.status())
                .param("uploadedBy", evidence.uploadedBy())
                .param("createdAt", utc(now))
                .param("uploadId", evidence.uploadId())
                .param("quarantineKey", evidence.quarantineKey())
                .param("expectedContentType", evidence.expectedContentType())
                .param("expectedSizeBytes", evidence.expectedSizeBytes())
                .update();
    }

    public List<ReturnEvidenceSummary> listEvidenceSummaries(UUID tenantId, UUID requestId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, expected_content_type, expected_size_bytes, status, created_at
                        FROM public.return_evidence
                        WHERE tenant_id = :tenantId AND return_request_id = :requestId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("requestId", requestId)
                .query((rs, rowNum) -> new ReturnEvidenceSummary(
                        rs.getObject("id", UUID.class),
                        rs.getString("expected_content_type"),
                        rs.getLong("expected_size_bytes"),
                        rs.getString("status"),
                        rs.getObject("created_at", java.time.OffsetDateTime.class)
                                .toInstant()))
                .list();
    }

    public Optional<ReturnEvidenceRecord> findEvidence(UUID tenantId, UUID evidenceId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, return_request_id, object_key, quarantine_key, upload_id,
                               expected_content_type, expected_size_bytes, sha256, content_type, status, uploaded_by
                        FROM public.return_evidence WHERE tenant_id = :tenantId AND id = :evidenceId
                        """)
                .param("tenantId", tenantId)
                .param("evidenceId", evidenceId)
                .query((rs, rowNum) -> new ReturnEvidenceRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getObject("return_request_id", UUID.class),
                        rs.getString("object_key"),
                        rs.getString("quarantine_key"),
                        rs.getObject("upload_id", UUID.class),
                        rs.getString("expected_content_type"),
                        rs.getLong("expected_size_bytes"),
                        rs.getString("sha256"),
                        rs.getString("content_type"),
                        rs.getString("status"),
                        rs.getString("uploaded_by")))
                .optional();
    }

    public void updateEvidenceVerdict(
            UUID tenantId, UUID evidenceId, String status, String sha256, String contentType, long verifiedSizeBytes) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("""
                        UPDATE public.return_evidence
                        SET status = :status, sha256 = :sha256, content_type = :contentType,
                            verified_size_bytes = :verifiedSizeBytes, verified_content_type = :contentType
                        WHERE tenant_id = :tenantId AND id = :evidenceId
                        """)
                .param("tenantId", tenantId)
                .param("evidenceId", evidenceId)
                .param("status", status)
                .param("sha256", sha256)
                .param("contentType", contentType)
                .param("verifiedSizeBytes", verifiedSizeBytes)
                .update();
    }

    private Optional<ReturnRequest> findRequest(UUID tenantId, UUID requestId, String lock) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + REQUEST_COLUMNS + " FROM public.return_requests WHERE tenant_id = :tenantId"
                        + " AND id = :id" + lock)
                .param("tenantId", tenantId)
                .param("id", requestId)
                .query(this::mapRequest)
                .optional();
    }

    private boolean operationMatches(
            UUID tenantId,
            String table,
            UUID requestId,
            UUID returnItemId,
            UUID locationId,
            int primaryQuantity,
            Integer secondaryQuantity,
            String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String quantityPredicate = secondaryQuantity == null
                ? "quantity = :primaryQuantity"
                : "restock_qty = :primaryQuantity AND quarantine_qty = :secondaryQuantity";
        Integer matchCount = jdbcClient
                .sql("SELECT count(*) FROM public." + table + " WHERE tenant_id = :tenantId"
                        + " AND return_request_id = :requestId AND return_item_id = :returnItemId"
                        + " AND stock_location_id = :locationId AND operation_key = :operationKey AND "
                        + quantityPredicate)
                .param("tenantId", tenantId)
                .param("requestId", requestId)
                .param("returnItemId", returnItemId)
                .param("locationId", locationId)
                .param("operationKey", operationKey)
                .param("primaryQuantity", primaryQuantity)
                .param("secondaryQuantity", secondaryQuantity)
                .query(Integer.class)
                .single();
        return matchCount != null && matchCount == 1;
    }

    private List<ReturnItem> findItems(UUID tenantId, UUID requestId, String lock) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + ITEM_COLUMNS + " FROM public.return_items WHERE tenant_id = :tenantId"
                        + " AND return_request_id = :requestId ORDER BY id ASC" + lock)
                .param("tenantId", tenantId)
                .param("requestId", requestId)
                .query(this::mapItem)
                .list();
    }

    private void insertItem(ReturnItem item) {
        jdbcClient
                .sql("""
                        INSERT INTO public.return_items (
                            id, tenant_id, return_request_id, order_id, order_item_id, shipment_id, requested_qty,
                            approved_qty, received_qty, inspected_qty, restock_qty, quarantine_qty, version, created_at,
                            updated_at
                        ) VALUES (
                            :id, :tenantId, :requestId, :orderId, :orderItemId, :shipmentId, :requestedQty,
                            :approvedQty, :receivedQty, :inspectedQty, :restockQty, :quarantineQty, :version,
                            :createdAt,
                            :updatedAt
                        )
                        """)
                .param("id", item.id())
                .param("tenantId", item.tenantId())
                .param("requestId", item.returnRequestId())
                .param("orderId", item.orderId())
                .param("orderItemId", item.orderItemId())
                .param("shipmentId", item.shipmentId())
                .param("requestedQty", item.requestedQty())
                .param("approvedQty", item.approvedQty())
                .param("receivedQty", item.receivedQty())
                .param("inspectedQty", item.inspectedQty())
                .param("restockQty", item.restockQty())
                .param("quarantineQty", item.quarantineQty())
                .param("version", item.version())
                .param("createdAt", utc(item.createdAt()))
                .param("updatedAt", utc(item.updatedAt()))
                .update();
    }

    private void conditionalItemQuantityUpdate(
            UUID tenantId, UUID itemId, String column, int quantity, String ceilingColumn, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int rows = jdbcClient
                .sql("UPDATE public.return_items SET " + column + " = " + column
                        + " + :quantity, version = version + 1, updated_at = :updatedAt WHERE tenant_id = :tenantId"
                        + " AND id = :itemId AND " + column + " + :quantity <= " + ceilingColumn)
                .param("tenantId", tenantId)
                .param("itemId", itemId)
                .param("quantity", quantity)
                .param("updatedAt", utc(now))
                .update();
        if (rows != 1) {
            throw new IllegalStateException("Return quantity is no longer eligible.");
        }
    }

    private void updateRequest(
            UUID tenantId,
            UUID requestId,
            ReturnRequestStatus status,
            String reviewer,
            String reviewReason,
            String receivedBy,
            Instant receivedAt,
            String resolutionReference,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("""
                        UPDATE public.return_requests
                        SET status = :status,
                            reviewed_by = COALESCE(:reviewer, reviewed_by),
                            reviewed_at = COALESCE(:reviewedAt, reviewed_at),
                            review_reason = COALESCE(:reviewReason, review_reason),
                            received_by = COALESCE(:receivedBy, received_by),
                            received_at = COALESCE(:receivedAt, received_at),
                            resolution_reference = COALESCE(:resolutionReference, resolution_reference),
                            version = version + 1, updated_at = GREATEST(created_at, updated_at, :updatedAt)
                        WHERE tenant_id = :tenantId AND id = :requestId
                        """)
                .param("tenantId", tenantId)
                .param("requestId", requestId)
                .param("status", status.name())
                .param("reviewer", reviewer)
                .param("reviewedAt", reviewer == null ? null : utc(now))
                .param("reviewReason", reviewReason)
                .param("receivedBy", receivedBy)
                .param("receivedAt", utc(receivedAt))
                .param("resolutionReference", resolutionReference)
                .param("updatedAt", utc(now))
                .update();
    }

    private ReturnRequest mapRequest(ResultSet rs, int rowNum) throws SQLException {
        return new ReturnRequest(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                ActorType.valueOf(rs.getString("requester_type")),
                rs.getString("requester_id"),
                ReturnReason.valueOf(rs.getString("reason")),
                ReturnResolution.valueOf(rs.getString("requested_resolution")),
                ReturnRequestStatus.valueOf(rs.getString("status")),
                rs.getString("policy_snapshot_json"),
                rs.getString("review_reason"),
                rs.getString("reviewed_by"),
                instant(rs.getObject("reviewed_at", OffsetDateTime.class)),
                rs.getString("received_by"),
                instant(rs.getObject("received_at", OffsetDateTime.class)),
                rs.getString("resolution_reference"),
                rs.getString("idempotency_reference"),
                rs.getLong("version"),
                instant(rs.getObject("created_at", OffsetDateTime.class)),
                instant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private ReturnItem mapItem(ResultSet rs, int rowNum) throws SQLException {
        return new ReturnItem(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("return_request_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("order_item_id", UUID.class),
                rs.getObject("shipment_id", UUID.class),
                rs.getInt("requested_qty"),
                rs.getInt("approved_qty"),
                rs.getInt("received_qty"),
                rs.getInt("inspected_qty"),
                rs.getInt("restock_qty"),
                rs.getInt("quarantine_qty"),
                rs.getLong("version"),
                instant(rs.getObject("created_at", OffsetDateTime.class)),
                instant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private ReturnResolutionObligation mapObligation(ResultSet rs, int rowNum) throws SQLException {
        return new ReturnResolutionObligation(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("return_request_id", UUID.class),
                rs.getObject("return_item_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("order_item_id", UUID.class),
                ReturnResolution.valueOf(rs.getString("requested_resolution")),
                ReturnResolutionObligationStatus.valueOf(rs.getString("status")),
                rs.getString("operation_key"),
                rs.getString("resolution_snapshot_json"),
                rs.getObject("resolved_reference_id", UUID.class),
                instant(rs.getObject("resolved_at", OffsetDateTime.class)),
                instant(rs.getObject("created_at", OffsetDateTime.class)),
                instant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
