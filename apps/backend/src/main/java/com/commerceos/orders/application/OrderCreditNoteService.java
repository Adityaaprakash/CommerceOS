package com.commerceos.orders.application;

import com.commerceos.orders.application.OrderCreditNoteDtos.OrderCreditNoteListResponse;
import com.commerceos.orders.application.OrderCreditNoteDtos.OriginalInvoiceBalanceSummary;
import com.commerceos.orders.application.OrderCreditNoteDtos.RefundCreditNoteLinkSummary;
import com.commerceos.orders.application.OrderCreditNoteDtos.RefundCreditNoteReconciliationResponse;
import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceResponse;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.AllocatedCreditNote;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.AllocatedCreditNoteLine;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.CreditNoteAllocationPlan;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.CreditNoteAllocationRequest;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.OriginalInvoiceCandidate;
import com.commerceos.orders.domain.Invoice;
import com.commerceos.orders.domain.InvoiceDocumentKind;
import com.commerceos.orders.domain.InvoiceItem;
import com.commerceos.orders.domain.InvoiceNumber;
import com.commerceos.orders.domain.InvoicePdfStatus;
import com.commerceos.orders.domain.InvoiceType;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.RefundCreditNoteLink;
import com.commerceos.orders.internal.persistence.InvoiceJdbcRepository;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.orders.internal.persistence.SequenceCounterJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Authoritative GST-reconciled credit note issuance, refund linkage, cumulative protection,
 * audit/outbox recording, and RBAC/ownership-enforced retrieval.
 */
@Service
public class OrderCreditNoteService implements OrderCreditNotePort {

    private static final Logger LOG = LoggerFactory.getLogger(OrderCreditNoteService.class);
    private static final String EVENT_CREDIT_NOTE_ISSUED = "orders.credit_note_issued.v1";

    private final MerchantAuthorizationGuard authGuard;
    private final OrderInvoiceService invoiceService;
    private final OrderJdbcRepository orderRepository;
    private final InvoiceJdbcRepository invoiceRepository;
    private final SequenceCounterJdbcRepository sequenceRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final JsonMapper jsonMapper;

    public OrderCreditNoteService(
            MerchantAuthorizationGuard authGuard,
            OrderInvoiceService invoiceService,
            OrderJdbcRepository orderRepository,
            InvoiceJdbcRepository invoiceRepository,
            SequenceCounterJdbcRepository sequenceRepository,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            JsonMapper jsonMapper) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.invoiceService = Objects.requireNonNull(invoiceService, "invoiceService must not be null");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.invoiceRepository = Objects.requireNonNull(invoiceRepository, "invoiceRepository must not be null");
        this.sequenceRepository = Objects.requireNonNull(sequenceRepository, "sequenceRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    @Override
    public IssuedCreditNotes issueCreditNotesForRefundInTx(IssueCreditNotesCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = command.tenantId();
        UUID orderId = command.orderId();

        Order order = orderRepository
                .lockByIdForUpdate(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));

        List<RefundCreditNoteLink> existingLinks =
                invoiceRepository.findCreditNoteLinksByRefundId(tenantId, command.refundId());
        if (!existingLinks.isEmpty()) {
            long credited = existingLinks.stream()
                    .mapToLong(RefundCreditNoteLink::allocatedTotalPaise)
                    .sum();
            List<UUID> ids = existingLinks.stream()
                    .map(RefundCreditNoteLink::creditNoteId)
                    .toList();
            return new IssuedCreditNotes(
                    ids, existingLinks, credited, Math.max(0L, command.totalRefundAmountPaise() - credited), false);
        }

        List<Invoice> originalInvoices = invoiceRepository.lockOriginalInvoicesByOrderIdForUpdate(tenantId, orderId);
        if (originalInvoices.isEmpty() || command.totalRefundAmountPaise() <= 0L) {
            return IssuedCreditNotes.empty(command.totalRefundAmountPaise());
        }

        List<OriginalInvoiceCandidate> candidates = loadCandidates(tenantId, originalInvoices);
        CreditNoteAllocationPlan plan = CreditNoteAllocationPolicy.allocate(
                candidates,
                new CreditNoteAllocationRequest(
                        command.totalRefundAmountPaise(),
                        command.itemTargets(),
                        command.shippingAmountPaise(),
                        command.codFeeAmountPaise(),
                        command.orderAdjustmentAmountPaise()));
        if (plan.allocations().isEmpty()) {
            return IssuedCreditNotes.empty(command.totalRefundAmountPaise());
        }

        List<UUID> issuedIds = new ArrayList<>(plan.allocations().size());
        List<RefundCreditNoteLink> links = new ArrayList<>(plan.allocations().size());
        String actorId = command.actorId() != null ? command.actorId() : "system:payments";
        ActorType actorType = command.actorType() != null ? command.actorType() : ActorType.SYSTEM;

        for (AllocatedCreditNote alloc : plan.allocations()) {
            Invoice cn = persistAllocatedCreditNote(tenantId, order, command, alloc, actorId);
            RefundCreditNoteLink link = persistCreditNoteLink(tenantId, order, command, alloc, cn, actorId);
            recordAuditAndOutbox(tenantId, order, command, cn, actorType, actorId);
            issuedIds.add(cn.id());
            links.add(link);
        }

        return new IssuedCreditNotes(issuedIds, links, plan.totalCreditedPaise(), plan.unallocatedAmountPaise(), true);
    }

    @Override
    public void ensureCreditNotePdfsReady(UUID tenantId, List<UUID> creditNoteIds) {
        if (creditNoteIds == null || creditNoteIds.isEmpty()) {
            return;
        }
        for (UUID id : creditNoteIds) {
            if (id == null) {
                continue;
            }
            try {
                invoiceService.ensurePdfReady(tenantId, id);
            } catch (RuntimeException ex) {
                LOG.warn("Credit note PDF generation deferred for creditNoteId={}", id);
            }
        }
    }

    @Override
    public RefundCreditNoteReconciliationResponse buildRefundCreditNoteReconciliation(
            UUID tenantId,
            UUID orderId,
            UUID refundId,
            long refundAmountPaise,
            boolean idempotentReplay,
            ActorType actorType,
            String actorId) {
        record Loaded(Order order, List<RefundCreditNoteLink> links, Map<UUID, Invoice> invoicesById) {}
        Loaded loaded = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Order order = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            List<RefundCreditNoteLink> links = invoiceRepository.findCreditNoteLinksByRefundId(tenantId, refundId);
            Map<UUID, Invoice> docs = new LinkedHashMap<>();
            for (Invoice inv : invoiceRepository.findByOrderId(tenantId, orderId)) {
                docs.put(inv.id(), inv);
            }
            for (Invoice cn : invoiceRepository.findCreditNotesByOrderId(tenantId, orderId)) {
                docs.put(cn.id(), cn);
            }
            return new Loaded(order, links, docs);
        });

        List<OrderInvoiceResponse> cnResponses = loaded.links().stream()
                .map(RefundCreditNoteLink::creditNoteId)
                .distinct()
                .map(id -> {
                    Invoice ensured = invoiceService.ensurePdfReady(tenantId, id);
                    return invoiceService.toSignedDocumentResponse(tenantId, ensured, actorType, actorId, true);
                })
                .toList();

        List<RefundCreditNoteLinkSummary> linkSummaries = toLinkSummaries(loaded.links(), loaded.invoicesById());
        long totalCredited = loaded.links().stream()
                .mapToLong(RefundCreditNoteLink::allocatedTotalPaise)
                .sum();
        return new RefundCreditNoteReconciliationResponse(
                refundId,
                orderId,
                loaded.order().displayNumber().value(),
                refundAmountPaise,
                totalCredited,
                Math.max(0L, refundAmountPaise - totalCredited),
                loaded.order().currency(),
                idempotentReplay,
                cnResponses,
                linkSummaries);
    }

    public OrderCreditNoteListResponse listMerchantOrderCreditNotes(
            AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        return listAuthorizedOrderCreditNotes(
                tenantId,
                orderId,
                ActorType.MERCHANT_USER,
                workspace.merchantUserId().toString());
    }

    public OrderInvoiceResponse getMerchantCreditNoteById(AuthenticatedActor actor, UUID tenantId, UUID creditNoteId) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        UUID resolvedId = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> invoiceRepository
                        .findById(tenantId, creditNoteId)
                        .filter(inv -> inv.type() == InvoiceType.CREDIT_NOTE)
                        .map(Invoice::id)
                        .orElseThrow(() -> CommerceOsException.notFound("Credit note was not found.")));
        Invoice ready = invoiceService.ensurePdfReady(tenantId, resolvedId);
        return invoiceService.toSignedDocumentResponse(
                tenantId,
                ready,
                ActorType.MERCHANT_USER,
                workspace.merchantUserId().toString(),
                true);
    }

    public OrderCreditNoteListResponse listShopperOrderCreditNotes(
            AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        UUID customerId = invoiceService.requireOwnedShopperCustomerId(actor, tenantId, orderId);
        return listAuthorizedOrderCreditNotes(tenantId, orderId, ActorType.SHOPPER, customerId.toString());
    }

    private OrderCreditNoteListResponse listAuthorizedOrderCreditNotes(
            UUID tenantId, UUID orderId, ActorType actorType, String actorId) {
        record Loaded(
                Order order,
                List<Invoice> originalInvoices,
                List<Invoice> creditNotes,
                List<RefundCreditNoteLink> links) {}
        Loaded loaded = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Order order = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            List<Invoice> originals = invoiceRepository.findByOrderId(tenantId, orderId);
            List<Invoice> cns = invoiceRepository.findCreditNotesByOrderId(tenantId, orderId);
            List<RefundCreditNoteLink> links = invoiceRepository.findCreditNoteLinksByOrderId(tenantId, orderId);
            return new Loaded(order, originals, cns, links);
        });

        List<OrderInvoiceResponse> cnResponses = loaded.creditNotes().stream()
                .map(cn -> {
                    Invoice ensured = invoiceService.ensurePdfReady(tenantId, cn.id());
                    return invoiceService.toSignedDocumentResponse(tenantId, ensured, actorType, actorId, false);
                })
                .toList();

        Map<UUID, Invoice> docsById = new LinkedHashMap<>();
        loaded.originalInvoices().forEach(inv -> docsById.put(inv.id(), inv));
        loaded.creditNotes().forEach(cn -> docsById.put(cn.id(), cn));
        Map<UUID, Long> creditedByOriginal = loaded.creditNotes().stream()
                .filter(cn -> cn.originalInvoiceId() != null)
                .collect(Collectors.groupingBy(
                        Invoice::originalInvoiceId, Collectors.summingLong(Invoice::grandTotalPaise)));

        List<OriginalInvoiceBalanceSummary> balances = loaded.originalInvoices().stream()
                .map(orig -> {
                    long credited = creditedByOriginal.getOrDefault(orig.id(), 0L);
                    return new OriginalInvoiceBalanceSummary(
                            orig.id(),
                            orig.invoiceNumber(),
                            orig.shipmentId(),
                            orig.grandTotalPaise(),
                            credited,
                            Math.max(0L, orig.grandTotalPaise() - credited));
                })
                .toList();

        long totalInvoiced = loaded.originalInvoices().stream()
                .mapToLong(Invoice::grandTotalPaise)
                .sum();
        long totalCredited = loaded.creditNotes().stream()
                .mapToLong(Invoice::grandTotalPaise)
                .sum();

        return new OrderCreditNoteListResponse(
                loaded.order().id(),
                loaded.order().displayNumber().value(),
                totalInvoiced,
                totalCredited,
                Math.max(0L, totalInvoiced - totalCredited),
                cnResponses,
                toLinkSummaries(loaded.links(), docsById),
                balances);
    }

    private List<OriginalInvoiceCandidate> loadCandidates(UUID tenantId, List<Invoice> originalInvoices) {
        List<OriginalInvoiceCandidate> candidates = new ArrayList<>(originalInvoices.size());
        for (Invoice orig : originalInvoices) {
            List<InvoiceItem> origItems = invoiceRepository.findItemsByInvoiceId(tenantId, orig.id());
            List<Invoice> priorCns = invoiceRepository.findCreditNotesByOriginalInvoiceId(tenantId, orig.id());
            List<InvoiceItem> priorCnItems =
                    invoiceRepository.findCreditNoteItemsByOriginalInvoiceId(tenantId, orig.id());
            candidates.add(new OriginalInvoiceCandidate(orig, origItems, priorCns, priorCnItems));
        }
        return candidates;
    }

    private Invoice persistAllocatedCreditNote(
            UUID tenantId, Order order, IssueCreditNotesCommand command, AllocatedCreditNote alloc, String actorId) {
        Invoice orig = alloc.originalInvoice();
        Instant now = command.dbNow();
        InvoiceNumber cnNumber = sequenceRepository.nextCreditNoteNumber(tenantId, orig.fiscalSeries(), now);
        UUID creditNoteId = UUID.randomUUID();
        String snapshotJson = buildCreditNoteSnapshotJson(orig, command, now);

        Invoice creditNote = new Invoice(
                creditNoteId,
                tenantId,
                order.id(),
                null,
                InvoiceType.CREDIT_NOTE,
                InvoiceDocumentKind.CREDIT_NOTE,
                orig.id(),
                orig.fiscalSeries(),
                cnNumber.value(),
                orig.currency(),
                alloc.subtotalPaise(),
                alloc.discountPaise(),
                alloc.shippingPaise(),
                alloc.shippingDiscountPaise(),
                alloc.codFeePaise(),
                alloc.taxablePaise(),
                alloc.cgstPaise(),
                alloc.sgstPaise(),
                alloc.utgstPaise(),
                alloc.igstPaise(),
                alloc.taxPaise(),
                alloc.grandTotalPaise(),
                snapshotJson,
                actorId,
                now,
                InvoicePdfStatus.PENDING,
                null,
                null,
                null,
                null,
                null,
                1L,
                now,
                now);
        invoiceRepository.insertInvoice(creditNote);
        invoiceRepository.insertInvoiceItems(
                buildCreditNoteItems(tenantId, creditNoteId, order.id(), alloc.lines(), now));
        return creditNote;
    }

    private static List<InvoiceItem> buildCreditNoteItems(
            UUID tenantId, UUID creditNoteId, UUID orderId, List<AllocatedCreditNoteLine> lines, Instant now) {
        if (lines.isEmpty()) {
            return List.of();
        }
        List<InvoiceItem> items = new ArrayList<>(lines.size());
        for (AllocatedCreditNoteLine line : lines) {
            InvoiceItem origItem = line.originalItem();
            items.add(new InvoiceItem(
                    UUID.randomUUID(),
                    tenantId,
                    creditNoteId,
                    orderId,
                    origItem.orderItemId(),
                    line.quantity(),
                    origItem.skuSnapshot(),
                    origItem.titleSnapshot(),
                    origItem.hsnCode(),
                    origItem.taxClass(),
                    origItem.gstRateBps(),
                    line.subtotalPaise(),
                    line.discountPaise(),
                    line.taxablePaise(),
                    line.cgstPaise(),
                    line.sgstPaise(),
                    line.utgstPaise(),
                    line.igstPaise(),
                    line.taxPaise(),
                    line.lineTotalPaise(),
                    now));
        }
        return items;
    }

    private RefundCreditNoteLink persistCreditNoteLink(
            UUID tenantId,
            Order order,
            IssueCreditNotesCommand command,
            AllocatedCreditNote alloc,
            Invoice creditNote,
            String actorId) {
        RefundCreditNoteLink link = new RefundCreditNoteLink(
                UUID.randomUUID(),
                tenantId,
                command.refundId(),
                order.id(),
                alloc.originalInvoice().id(),
                creditNote.id(),
                command.operationKey(),
                alloc.subtotalPaise(),
                alloc.discountPaise(),
                alloc.shippingPaise(),
                alloc.shippingDiscountPaise(),
                alloc.codFeePaise(),
                alloc.taxablePaise(),
                alloc.taxPaise(),
                alloc.grandTotalPaise(),
                command.dbNow());
        invoiceRepository.insertCreditNoteLink(link);
        return link;
    }

    private String buildCreditNoteSnapshotJson(
            Invoice originalInvoice, IssueCreditNotesCommand command, Instant issuedAt) {
        JsonNode origNode = readJsonTree(originalInvoice.snapshotJson());
        ObjectNode root = origNode.isObject() ? ((ObjectNode) origNode).deepCopy() : jsonMapper.createObjectNode();
        root.remove("carrier");
        root.remove("trackingNumber");
        root.put("originalInvoiceId", originalInvoice.id().toString());
        root.put("originalInvoiceNumber", originalInvoice.invoiceNumber());
        root.put("refundId", command.refundId().toString());
        if (command.refundChannel() != null) {
            root.put("refundChannel", command.refundChannel());
        }
        if (command.reasonCode() != null) {
            root.put("reasonCode", command.reasonCode());
        }
        if (command.reason() != null) {
            root.put("reason", command.reason());
        }
        root.put("issuedAt", issuedAt.toString());
        try {
            return jsonMapper.writeValueAsString(root);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed serializing credit note snapshot JSON", ex);
        }
    }

    private void recordAuditAndOutbox(
            UUID tenantId,
            Order order,
            IssueCreditNotesCommand command,
            Invoice creditNote,
            ActorType actorType,
            String actorId) {
        Instant now = command.dbNow();
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                actorType,
                null,
                "orders.credit_note_issued",
                "credit_note:" + creditNote.id(),
                AuditResult.SUCCESS,
                Map.of(
                        "orderId", order.id().toString(),
                        "originalInvoiceId", creditNote.originalInvoiceId().toString(),
                        "refundId", command.refundId().toString(),
                        "creditNoteNumber", creditNote.invoiceNumber(),
                        "grandTotalPaise", creditNote.grandTotalPaise()),
                now,
                command.correlationId()));

        Map<String, Object> outboxPayload = new LinkedHashMap<>();
        outboxPayload.put("creditNoteId", creditNote.id().toString());
        outboxPayload.put("creditNoteNumber", creditNote.invoiceNumber());
        outboxPayload.put("originalInvoiceId", creditNote.originalInvoiceId().toString());
        outboxPayload.put("refundId", command.refundId().toString());
        outboxPayload.put("orderId", order.id().toString());
        outboxPayload.put("orderDisplayNumber", order.displayNumber().value());
        outboxPayload.put("grandTotalPaise", creditNote.grandTotalPaise());
        outboxPayload.put("currency", creditNote.currency());
        outboxPayload.put("issuedAt", now.toString());
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "CREDIT_NOTE",
                creditNote.id().toString(),
                1L,
                EVENT_CREDIT_NOTE_ISSUED,
                1,
                outboxPayload,
                now,
                null));
    }

    private static List<RefundCreditNoteLinkSummary> toLinkSummaries(
            List<RefundCreditNoteLink> links, Map<UUID, Invoice> docsById) {
        return links.stream()
                .map(link -> {
                    Invoice orig = docsById.get(link.originalInvoiceId());
                    Invoice cn = docsById.get(link.creditNoteId());
                    return new RefundCreditNoteLinkSummary(
                            link.id(),
                            link.refundId(),
                            link.originalInvoiceId(),
                            orig != null ? orig.invoiceNumber() : null,
                            link.creditNoteId(),
                            cn != null ? cn.invoiceNumber() : null,
                            link.allocatedTotalPaise(),
                            cn != null ? cn.currency() : (orig != null ? orig.currency() : "INR"),
                            link.createdAt());
                })
                .toList();
    }

    private JsonNode readJsonTree(String json) {
        if (json == null || json.isBlank()) {
            return jsonMapper.createObjectNode();
        }
        try {
            return jsonMapper.readTree(json);
        } catch (RuntimeException ex) {
            return jsonMapper.createObjectNode();
        }
    }
}
