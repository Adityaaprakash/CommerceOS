package com.commerceos.orders.application;

import com.commerceos.orders.domain.CancellationRequest;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.Invoice;
import com.commerceos.orders.domain.InvoiceDocumentKind;
import com.commerceos.orders.domain.InvoiceItem;
import com.commerceos.orders.domain.InvoiceType;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.internal.persistence.CancellationRequestJdbcRepository;
import com.commerceos.orders.internal.persistence.InvoiceJdbcRepository;
import com.commerceos.orders.internal.persistence.InvoiceJdbcRepository.TaxExportInvoiceRow;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strictly PII-free application read facade exposing immutable purchase-time order, line, and
 * cancellation monetary snapshots for derived analytics normalization and bounded backfill.
 */
@Service
public class OrderAnalyticsReadService {

    private final OrderJdbcRepository orderRepository;
    private final CancellationRequestJdbcRepository cancellationRepository;
    private final InvoiceJdbcRepository invoiceRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public OrderAnalyticsReadService(
            OrderJdbcRepository orderRepository,
            CancellationRequestJdbcRepository cancellationRepository,
            InvoiceJdbcRepository invoiceRepository,
            TenantTransactionExecutor tenantTxExecutor,
            JsonMapper jsonMapper) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.cancellationRepository =
                Objects.requireNonNull(cancellationRepository, "cancellationRepository must not be null");
        this.invoiceRepository = Objects.requireNonNull(invoiceRepository, "invoiceRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public record OrderItemSnapshot(
            UUID id,
            int orderedQty,
            long lineSubtotalPaise,
            long discountPaise,
            long taxablePaise,
            long taxTotalPaise,
            long lineTotalPaise) {}

    public record OrderSnapshot(
            UUID id,
            UUID tenantId,
            UUID parentOrderId,
            UUID exchangeId,
            OrderPaymentMethod paymentMethod,
            boolean testOrder,
            OrderStatus status,
            String currency,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long taxPaise,
            long grandTotalPaise,
            Instant confirmedAt,
            Instant cancelledAt,
            Instant createdAt,
            List<OrderItemSnapshot> items) {

        public long netShippingPaise() {
            return Math.max(0L, shippingPaise - shippingDiscountPaise);
        }

        public Instant authoritativeConfirmedAt() {
            return confirmedAt != null ? confirmedAt : createdAt;
        }
    }

    public record CancelledLineSnapshot(UUID orderItemId, int quantity) {}

    public record TaxDocumentLineSnapshot(
            UUID id,
            String skuSnapshot,
            String titleSnapshot,
            String hsnCode,
            String taxClass,
            int gstRateBps,
            int quantity,
            long subtotalPaise,
            long discountPaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long lineTotalPaise) {}

    public record TaxDocumentSnapshot(
            UUID invoiceId,
            UUID orderId,
            String orderDisplayNumber,
            InvoiceType type,
            InvoiceDocumentKind documentKind,
            String fiscalSeries,
            String invoiceNumber,
            String originalInvoiceNumber,
            String currency,
            Instant issuedAt,
            String sellerLegalName,
            String sellerGstin,
            String sellerStateCode,
            String placeOfSupplyStateCode,
            String supplyType,
            long subtotalPaise,
            long discountPaise,
            long netShippingPaise,
            long codFeePaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise,
            List<TaxDocumentLineSnapshot> lines) {}

    public record CancellationSnapshot(
            UUID id,
            UUID tenantId,
            UUID orderId,
            CancellationRequestStatus status,
            UUID financialRecoveryReference,
            List<CancelledLineSnapshot> lines,
            Instant resolvedAt,
            Instant updatedAt) {

        public Instant authoritativeOccurredAt() {
            return resolvedAt != null ? resolvedAt : updatedAt;
        }
    }

    public Optional<OrderSnapshot> findOrderSnapshot(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> orderRepository.findById(tenantId, orderId).map(o -> toSnapshot(tenantId, o)));
    }

    public Optional<CancellationSnapshot> findCancellationSnapshot(UUID tenantId, UUID cancellationRequestId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(cancellationRequestId, "cancellationRequestId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> cancellationRepository
                        .findById(tenantId, cancellationRequestId)
                        .map(this::toCancelSnapshot));
    }

    public List<OrderSnapshot> listOrdersForBackfill(
            UUID tenantId, Instant cursorCreatedAt, UUID cursorId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int bounded = Math.max(1, Math.min(batchSize, 500));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () ->
                        orderRepository
                                .listOrdersForAnalyticsBackfill(tenantId, cursorCreatedAt, cursorId, bounded)
                                .stream()
                                .map(o -> toSnapshot(tenantId, o))
                                .toList());
    }

    public List<CancellationSnapshot> listAppliedCancellationsForBackfill(
            UUID tenantId, Instant cursorUpdatedAt, UUID cursorId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int bounded = Math.max(1, Math.min(batchSize, 500));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () ->
                        cancellationRepository
                                .listAppliedForAnalyticsBackfill(tenantId, cursorUpdatedAt, cursorId, bounded)
                                .stream()
                                .map(this::toCancelSnapshot)
                                .toList());
    }

    public List<TaxDocumentSnapshot> listTaxDocumentsForExport(
            UUID tenantId,
            Instant startInclusiveUtc,
            Instant endExclusiveUtc,
            Instant snapshotAt,
            Instant cursorIssuedAt,
            UUID cursorId,
            int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(startInclusiveUtc, "startInclusiveUtc must not be null");
        Objects.requireNonNull(endExclusiveUtc, "endExclusiveUtc must not be null");
        Objects.requireNonNull(snapshotAt, "snapshotAt must not be null");
        int bounded = Math.max(1, Math.min(batchSize, 500));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<TaxExportInvoiceRow> rows = invoiceRepository.listForTaxExport(
                    tenantId, startInclusiveUtc, endExclusiveUtc, snapshotAt, cursorIssuedAt, cursorId, bounded);
            if (rows.isEmpty()) {
                return List.of();
            }
            List<UUID> invoiceIds = rows.stream().map(r -> r.invoice().id()).toList();
            Map<UUID, List<InvoiceItem>> itemsByInvoice =
                    invoiceRepository.findItemsByInvoiceIds(tenantId, invoiceIds).stream()
                            .collect(Collectors.groupingBy(InvoiceItem::invoiceId));
            return rows.stream()
                    .map(r -> toTaxDocumentSnapshot(
                            r, itemsByInvoice.getOrDefault(r.invoice().id(), List.of())))
                    .toList();
        });
    }

    private TaxDocumentSnapshot toTaxDocumentSnapshot(TaxExportInvoiceRow row, List<InvoiceItem> items) {
        Invoice inv = row.invoice();
        JsonNode snap = parseSnapshotObject(inv.snapshotJson());
        JsonNode seller = snap.path("seller");
        List<TaxDocumentLineSnapshot> lines = items.stream()
                .map(i -> new TaxDocumentLineSnapshot(
                        i.id(),
                        i.skuSnapshot(),
                        i.titleSnapshot(),
                        i.hsnCode(),
                        i.taxClass(),
                        i.gstRateBps(),
                        i.quantity(),
                        i.subtotalPaise(),
                        i.discountPaise(),
                        i.taxablePaise(),
                        i.cgstPaise(),
                        i.sgstPaise(),
                        i.utgstPaise(),
                        i.igstPaise(),
                        i.taxPaise(),
                        i.lineTotalPaise()))
                .toList();
        String orderDisplay =
                row.orderDisplayNumber() != null && !row.orderDisplayNumber().isBlank()
                        ? row.orderDisplayNumber()
                        : snap.path("orderDisplayNumber").asString("");
        return new TaxDocumentSnapshot(
                inv.id(),
                inv.orderId(),
                orderDisplay,
                inv.type(),
                inv.documentKind(),
                inv.fiscalSeries(),
                inv.invoiceNumber(),
                row.originalInvoiceNumber(),
                inv.currency(),
                inv.issuedAt(),
                seller.path("legalName").asString(""),
                seller.path("gstin").asString(""),
                seller.path("registeredStateCode").asString(""),
                snap.path("placeOfSupplyStateCode").asString(""),
                snap.path("supplyType").asString(""),
                inv.subtotalPaise(),
                inv.discountPaise(),
                Math.max(0L, inv.shippingPaise() - inv.shippingDiscountPaise()),
                inv.codFeePaise(),
                inv.taxablePaise(),
                inv.cgstPaise(),
                inv.sgstPaise(),
                inv.utgstPaise(),
                inv.igstPaise(),
                inv.taxPaise(),
                inv.grandTotalPaise(),
                lines);
    }

    private JsonNode parseSnapshotObject(String json) {
        if (json == null || json.isBlank()) {
            return jsonMapper.createObjectNode();
        }
        try {
            return jsonMapper.readTree(json);
        } catch (RuntimeException ex) {
            return jsonMapper.createObjectNode();
        }
    }

    private OrderSnapshot toSnapshot(UUID tenantId, Order order) {
        List<OrderItem> rawItems = orderRepository.findItemsByOrderId(tenantId, order.id());
        List<OrderItemSnapshot> items = rawItems.stream()
                .map(i -> new OrderItemSnapshot(
                        i.id(),
                        i.orderedQty(),
                        i.lineSubtotalPaise(),
                        i.discountPaise(),
                        i.taxablePaise(),
                        i.lineTaxTotalPaise(),
                        i.lineTotalPaise()))
                .toList();
        return new OrderSnapshot(
                order.id(),
                order.tenantId(),
                order.parentOrderId(),
                order.exchangeId(),
                order.paymentMethod(),
                order.testOrder(),
                order.status(),
                order.currency(),
                order.subtotalPaise(),
                order.discountPaise(),
                order.shippingPaise(),
                order.shippingDiscountPaise(),
                order.codFeePaise(),
                order.taxablePaise(),
                order.taxPaise(),
                order.grandTotalPaise(),
                order.confirmedAt(),
                order.cancelledAt(),
                order.createdAt(),
                items);
    }

    private CancellationSnapshot toCancelSnapshot(CancellationRequest req) {
        List<CancelledLineSnapshot> lines = parseCancelledLines(req.itemsSnapshotJson());
        return new CancellationSnapshot(
                req.id(),
                req.tenantId(),
                req.orderId(),
                req.status(),
                req.financialRecoveryReference(),
                lines,
                req.resolvedAt(),
                req.updatedAt());
    }

    private List<CancelledLineSnapshot> parseCancelledLines(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = jsonMapper.readTree(json);
            if (!root.isArray()) {
                return List.of();
            }
            List<CancelledLineSnapshot> lines = new java.util.ArrayList<>(root.size());
            for (JsonNode node : root) {
                if (node.hasNonNull("orderItemId") && node.hasNonNull("quantity")) {
                    UUID itemId = UUID.fromString(node.get("orderItemId").asString());
                    int qty = node.get("quantity").asInt();
                    if (qty > 0) {
                        lines.add(new CancelledLineSnapshot(itemId, qty));
                    }
                }
            }
            return List.copyOf(lines);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }
}
