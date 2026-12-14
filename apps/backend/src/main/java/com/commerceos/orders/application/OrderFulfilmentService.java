package com.commerceos.orders.application;

import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.StockLocationAddress;
import com.commerceos.orders.application.OrderInvoiceDtos.InvoicePartySnapshot;
import com.commerceos.orders.application.OrderInvoiceDtos.InvoiceSellerSnapshot;
import com.commerceos.orders.domain.Invoice;
import com.commerceos.orders.domain.InvoiceAllocationPolicy;
import com.commerceos.orders.domain.InvoiceAllocationPolicy.AllocatedInvoiceAmounts;
import com.commerceos.orders.domain.InvoiceAllocationPolicy.AllocatedLineAmounts;
import com.commerceos.orders.domain.InvoiceDocumentKind;
import com.commerceos.orders.domain.InvoiceItem;
import com.commerceos.orders.domain.InvoiceNumber;
import com.commerceos.orders.domain.InvoicePdfStatus;
import com.commerceos.orders.domain.InvoiceType;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.domain.OrderStatusHistoryEntry;
import com.commerceos.orders.internal.persistence.InvoiceJdbcRepository;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.orders.internal.persistence.SequenceCounterJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantTaxSettings;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * Authoritative PostgreSQL application service implementing {@link OrderFulfilmentPort}.
 *
 * <p>Executes inside the caller's tenant transaction following strict lock hierarchy: {@code
 * orders (FOR UPDATE) -> order_items (ORDER BY id ASC FOR UPDATE) -> sequence_counters ->
 * invoices/invoice_items}. Never runs external storage I/O inside locked transactions.
 */
@Service
public class OrderFulfilmentService implements OrderFulfilmentPort {

    private static final String EVENT_INVOICE_ISSUED = "orders.invoice_issued.v1";
    private static final String EVENT_ORDER_COMPLETED = "orders.completed.v1";

    private final OrderJdbcRepository orderRepository;
    private final InvoiceJdbcRepository invoiceRepository;
    private final SequenceCounterJdbcRepository sequenceRepository;
    private final OrderExchangeService orderExchangeService;
    private final TenantDirectory tenantDirectory;
    private final InventoryReadFacade inventoryReadFacade;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public OrderFulfilmentService(
            OrderJdbcRepository orderRepository,
            InvoiceJdbcRepository invoiceRepository,
            SequenceCounterJdbcRepository sequenceRepository,
            OrderExchangeService orderExchangeService,
            TenantDirectory tenantDirectory,
            InventoryReadFacade inventoryReadFacade,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            JsonMapper jsonMapper,
            Clock clock) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.invoiceRepository = Objects.requireNonNull(invoiceRepository, "invoiceRepository must not be null");
        this.sequenceRepository = Objects.requireNonNull(sequenceRepository, "sequenceRepository must not be null");
        this.orderExchangeService =
                Objects.requireNonNull(orderExchangeService, "orderExchangeService must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade, "inventoryReadFacade must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public OrderFulfilmentContext lockOrderAndItemsForFulfilment(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Order order = orderRepository
                    .lockByIdForUpdate(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            List<OrderItem> items = orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
            List<OrderItemAddon> addons = orderRepository.findAddonsByOrderId(tenantId, orderId);
            Map<UUID, List<OrderItemAddon>> addonsByItemId =
                    addons.stream().collect(Collectors.groupingBy(OrderItemAddon::orderItemId));
            Instant dbNow = orderRepository.dbClockNow(tenantId);
            return new OrderFulfilmentContext(order, items, addonsByItemId, dbNow);
        });
    }

    @Override
    public OrderFulfilmentContext readOrderAndItemsForFulfilment(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Order order = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            List<OrderItem> items = orderRepository.findItemsByOrderId(tenantId, orderId);
            List<OrderItemAddon> addons = orderRepository.findAddonsByOrderId(tenantId, orderId);
            Map<UUID, List<OrderItemAddon>> addonsByItemId =
                    addons.stream().collect(Collectors.groupingBy(OrderItemAddon::orderItemId));
            Instant dbNow = orderRepository.dbClockNow(tenantId);
            return new OrderFulfilmentContext(order, items, addonsByItemId, dbNow);
        });
    }

    @Override
    public Order markProcessingForPacking(
            UUID tenantId, UUID orderId, ActorType actorType, String actorId, String correlationId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Order order = orderRepository
                    .lockByIdForUpdate(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            if (order.status() != OrderStatus.CONFIRMED) {
                return order;
            }
            Instant now = orderRepository.dbClockNow(tenantId);
            ActorType effectiveType = defaultActorType(actorType);
            String effectiveActor = defaultActorId(actorId);
            if (orderRepository.transitionFulfilmentStatus(
                            tenantId,
                            orderId,
                            OrderStatus.CONFIRMED,
                            OrderStatus.PROCESSING,
                            order.version(),
                            null,
                            now)
                    != 1) {
                throw CommerceOsException.conflict("Concurrent order modification prevented packing.");
            }
            orderRepository.insertStatusHistory(new OrderStatusHistoryEntry(
                    UUID.randomUUID(),
                    tenantId,
                    orderId,
                    OrderStatus.CONFIRMED,
                    OrderStatus.PROCESSING,
                    effectiveActor,
                    effectiveType,
                    "Packing started",
                    now,
                    correlationId));
            return orderRepository.findById(tenantId, orderId).orElseThrow();
        });
    }

    @Override
    public DispatchSettlementOutcome settleDispatchAndIssueInvoice(SettleDispatchCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");
        UUID shipmentId = Objects.requireNonNull(command.shipmentId(), "shipmentId must not be null");
        UUID originLocationId = Objects.requireNonNull(command.originLocationId(), "originLocationId must not be null");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Order order = loadAndVerifyOrderForDispatch(tenantId, orderId);
            List<OrderItem> items = orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
            var existingInvoice = invoiceRepository.findByShipmentId(tenantId, shipmentId);
            if (existingInvoice.isPresent()) {
                Invoice inv = existingInvoice.get();
                return new DispatchSettlementOutcome(
                        order, inv.id(), inv.invoiceNumber(), inv.fiscalSeries(), inv.grandTotalPaise(), false);
            }

            incrementShippedQuantities(tenantId, orderId, command.dispatchedQtyByOrderItemId());

            Instant now = clock.instant();
            ActorType actorType = defaultActorType(command.actorType());
            String actorId = defaultActorId(command.actorId());
            Order effectiveOrder = transitionToProcessingIfConfirmed(
                    tenantId, orderId, shipmentId, order, actorType, actorId, now, command.correlationId());

            Invoice issuedInvoice = persistDispatchInvoiceAndItems(
                    tenantId, orderId, shipmentId, originLocationId, effectiveOrder, items, command, actorId, now);
            recordInvoiceIssuedAuditAndOutbox(
                    tenantId, effectiveOrder, issuedInvoice, actorType, actorId, now, command.correlationId());

            return new DispatchSettlementOutcome(
                    effectiveOrder,
                    issuedInvoice.id(),
                    issuedInvoice.invoiceNumber(),
                    issuedInvoice.fiscalSeries(),
                    issuedInvoice.grandTotalPaise(),
                    true);
        });
    }

    private Order loadAndVerifyOrderForDispatch(UUID tenantId, UUID orderId) {
        Order order = orderRepository
                .lockByIdForUpdate(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
        if (order.status() != OrderStatus.CONFIRMED && order.status() != OrderStatus.PROCESSING) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Order in status " + order.status() + " cannot be dispatched.");
        }
        if (order.exceptionFlag()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Order has an unresolved financial or stock exception and cannot be dispatched.");
        }
        return order;
    }

    private void incrementShippedQuantities(
            UUID tenantId, UUID orderId, Map<UUID, Integer> dispatchedQtyByOrderItemId) {
        for (Map.Entry<UUID, Integer> entry : dispatchedQtyByOrderItemId.entrySet()) {
            int updated = orderRepository.incrementItemShippedQty(tenantId, orderId, entry.getKey(), entry.getValue());
            if (updated != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Dispatched quantity exceeds allocated allowance for order item " + entry.getKey() + ".");
            }
        }
    }

    private Order transitionToProcessingIfConfirmed(
            UUID tenantId,
            UUID orderId,
            UUID shipmentId,
            Order order,
            ActorType actorType,
            String actorId,
            Instant now,
            String correlationId) {
        if (order.status() != OrderStatus.CONFIRMED) {
            return order;
        }
        int transitioned = orderRepository.transitionFulfilmentStatus(
                tenantId, orderId, OrderStatus.CONFIRMED, OrderStatus.PROCESSING, order.version(), null, now);
        if (transitioned != 1) {
            throw CommerceOsException.conflict("Concurrent order modification prevented dispatch.");
        }
        orderRepository.insertStatusHistory(new OrderStatusHistoryEntry(
                UUID.randomUUID(),
                tenantId,
                orderId,
                OrderStatus.CONFIRMED,
                OrderStatus.PROCESSING,
                actorId,
                actorType,
                "Shipment " + shipmentId + " dispatched",
                now,
                correlationId));
        return orderRepository
                .findById(tenantId, orderId)
                .orElseThrow(() -> new IllegalStateException("Order disappeared after PROCESSING update"));
    }

    private Invoice persistDispatchInvoiceAndItems(
            UUID tenantId,
            UUID orderId,
            UUID shipmentId,
            UUID originLocationId,
            Order effectiveOrder,
            List<OrderItem> items,
            SettleDispatchCommand command,
            String actorId,
            Instant now) {
        List<Invoice> priorInvoices = invoiceRepository.findByOrderId(tenantId, orderId);
        List<InvoiceItem> priorInvoiceItems = invoiceRepository.findItemsByOrderId(tenantId, orderId);
        AllocatedInvoiceAmounts allocated = InvoiceAllocationPolicy.allocateForDispatch(
                effectiveOrder, items, priorInvoices, priorInvoiceItems, command.dispatchedQtyByOrderItemId());

        TenantRecord tenant = tenantDirectory
                .findTenantById(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
        TenantTaxSettings taxSettings = tenantDirectory
                .findTaxSettings(tenantId)
                .orElseThrow(() -> CommerceOsException.conflict("Tenant tax settings are not configured."));
        PublicTenantProfile profile =
                tenantDirectory.findPublicTenantProfile(tenantId).orElse(null);
        StockLocationAddress originAddress = resolveOriginAddress(tenantId, originLocationId);

        JsonNode orderPolicy = readJsonTree(effectiveOrder.policySnapshotJson());
        GstRegistrationType docGstType = resolvePurchaseGstType(orderPolicy, taxSettings);
        InvoiceDocumentKind docKind = InvoiceDocumentKind.forInvoice(docGstType);
        int fiscalYear =
                ZonedDateTime.ofInstant(now, ZoneId.of(tenant.timezone())).getYear();
        String fiscalSeries = InvoiceNumber.normalizeFiscalSeries(taxSettings.fiscalSeries(), fiscalYear);
        InvoiceNumber invoiceNumber = sequenceRepository.nextInvoiceNumber(tenantId, fiscalSeries, now);

        UUID invoiceId = UUID.randomUUID();
        String snapshotJson = buildInvoiceSnapshotJson(
                effectiveOrder, command, docGstType, taxSettings, profile, originAddress, orderPolicy, now);

        Invoice invoice = new Invoice(
                invoiceId,
                tenantId,
                orderId,
                shipmentId,
                InvoiceType.INVOICE,
                docKind,
                null,
                fiscalSeries,
                invoiceNumber.value(),
                effectiveOrder.currency(),
                allocated.subtotalPaise(),
                allocated.discountPaise(),
                allocated.shippingPaise(),
                allocated.shippingDiscountPaise(),
                allocated.codFeePaise(),
                allocated.taxablePaise(),
                allocated.cgstPaise(),
                allocated.sgstPaise(),
                allocated.utgstPaise(),
                allocated.igstPaise(),
                allocated.taxPaise(),
                allocated.grandTotalPaise(),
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
        invoiceRepository.insertInvoice(invoice);
        invoiceRepository.insertInvoiceItems(buildInvoiceItems(tenantId, invoiceId, orderId, allocated.lines(), now));
        return invoice;
    }

    private StockLocationAddress resolveOriginAddress(UUID tenantId, UUID originLocationId) {
        return inventoryReadFacade
                .findStockLocationAddress(tenantId, originLocationId)
                .or(() -> inventoryReadFacade.findActiveStockLocationAddress(tenantId))
                .orElse(null);
    }

    private static List<InvoiceItem> buildInvoiceItems(
            UUID tenantId, UUID invoiceId, UUID orderId, List<AllocatedLineAmounts> lines, Instant now) {
        List<InvoiceItem> invoiceItems = new ArrayList<>(lines.size());
        for (AllocatedLineAmounts line : lines) {
            OrderItem oi = line.orderItem();
            invoiceItems.add(new InvoiceItem(
                    UUID.randomUUID(),
                    tenantId,
                    invoiceId,
                    orderId,
                    oi.id(),
                    line.quantity(),
                    oi.skuSnapshot(),
                    oi.titleSnapshot(),
                    oi.hsnCode(),
                    oi.taxClass(),
                    oi.gstRateBps(),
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
        return invoiceItems;
    }

    private void recordInvoiceIssuedAuditAndOutbox(
            UUID tenantId,
            Order effectiveOrder,
            Invoice invoice,
            ActorType actorType,
            String actorId,
            Instant now,
            String correlationId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                actorType,
                null,
                "orders.invoice_issued",
                "invoice:" + invoice.id(),
                AuditResult.SUCCESS,
                Map.of(
                        "orderId", effectiveOrder.id().toString(),
                        "shipmentId", invoice.shipmentId().toString(),
                        "invoiceNumber", invoice.invoiceNumber(),
                        "documentKind", invoice.documentKind().name(),
                        "grandTotalPaise", invoice.grandTotalPaise()),
                now,
                correlationId));

        Map<String, Object> outboxPayload = new LinkedHashMap<>();
        outboxPayload.put("invoiceId", invoice.id().toString());
        outboxPayload.put("orderId", effectiveOrder.id().toString());
        outboxPayload.put("orderDisplayNumber", effectiveOrder.displayNumber().value());
        outboxPayload.put("shipmentId", invoice.shipmentId().toString());
        outboxPayload.put("invoiceNumber", invoice.invoiceNumber());
        outboxPayload.put("documentKind", invoice.documentKind().name());
        outboxPayload.put("grandTotalPaise", invoice.grandTotalPaise());
        outboxPayload.put("currency", effectiveOrder.currency());
        outboxPayload.put("issuedAt", now.toString());
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "INVOICE",
                invoice.id().toString(),
                1L,
                EVENT_INVOICE_ISSUED,
                1,
                outboxPayload,
                now,
                null));
    }

    @Override
    public DeliveryOrderUpdateOutcome recordDeliveryOnOrder(RecordDeliveryCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");
        UUID shipmentId = Objects.requireNonNull(command.shipmentId(), "shipmentId must not be null");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Order order = lockOrderForDelivery(tenantId, orderId);
            orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
            incrementDeliveredQuantities(tenantId, orderId, command.deliveredQtyByOrderItemId());

            List<OrderItem> refreshedItems = orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
            if (shouldCompleteOrder(command.allOrderShipmentsDelivered(), refreshedItems, order)) {
                Order completed = completeDeliveredOrder(
                        tenantId,
                        orderId,
                        shipmentId,
                        order,
                        defaultActorType(command.actorType()),
                        defaultActorId(command.actorId()),
                        clock.instant(),
                        command.correlationId());
                return new DeliveryOrderUpdateOutcome(completed, true);
            }

            Order current = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> new IllegalStateException("Order vanished after delivery update"));
            return new DeliveryOrderUpdateOutcome(current, false);
        });
    }

    private Order lockOrderForDelivery(UUID tenantId, UUID orderId) {
        Order order = orderRepository
                .lockByIdForUpdate(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
        if (order.status() != OrderStatus.PROCESSING && order.status() != OrderStatus.COMPLETED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Order in status " + order.status() + " cannot record delivery.");
        }
        return order;
    }

    private void incrementDeliveredQuantities(
            UUID tenantId, UUID orderId, Map<UUID, Integer> deliveredQtyByOrderItemId) {
        for (Map.Entry<UUID, Integer> entry : deliveredQtyByOrderItemId.entrySet()) {
            int updated =
                    orderRepository.incrementItemDeliveredQty(tenantId, orderId, entry.getKey(), entry.getValue());
            if (updated != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Delivered quantity exceeds shipped quantity for order item " + entry.getKey() + ".");
            }
        }
    }

    private static boolean shouldCompleteOrder(
            boolean allOrderShipmentsDelivered, List<OrderItem> refreshedItems, Order order) {
        return allOrderShipmentsDelivered
                && order.status() == OrderStatus.PROCESSING
                && refreshedItems.stream()
                        .allMatch(item -> item.deliveredQty() >= (item.orderedQty() - item.cancelledQty())
                                && item.shippedQty() >= (item.orderedQty() - item.cancelledQty()));
    }

    private Order completeDeliveredOrder(
            UUID tenantId,
            UUID orderId,
            UUID shipmentId,
            Order order,
            ActorType actorType,
            String actorId,
            Instant now,
            String correlationId) {
        int transitioned = orderRepository.transitionFulfilmentStatus(
                tenantId, orderId, OrderStatus.PROCESSING, OrderStatus.COMPLETED, order.version(), now, now);
        if (transitioned != 1) {
            throw CommerceOsException.conflict("Concurrent order modification prevented completion.");
        }
        orderRepository.insertStatusHistory(new OrderStatusHistoryEntry(
                UUID.randomUUID(),
                tenantId,
                orderId,
                OrderStatus.PROCESSING,
                OrderStatus.COMPLETED,
                actorId,
                actorType,
                "All eligible order items delivered (shipment " + shipmentId + ")",
                now,
                correlationId));

        Order completed = orderRepository
                .findById(tenantId, orderId)
                .orElseThrow(() -> new IllegalStateException("Order vanished after completion"));
        if (completed.exchangeId() != null) {
            orderExchangeService.markExchangeCompletedInTx(tenantId, completed.exchangeId(), now);
        }
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "ORDER",
                orderId.toString(),
                completed.version(),
                EVENT_ORDER_COMPLETED,
                1,
                Map.of(
                        "orderId", orderId.toString(),
                        "displayNumber", completed.displayNumber().value(),
                        "completedAt", now.toString()),
                now,
                null));
        return completed;
    }

    private static ActorType defaultActorType(ActorType actorType) {
        return actorType == null ? ActorType.MERCHANT_USER : actorType;
    }

    private static String defaultActorId(String actorId) {
        return actorId == null || actorId.isBlank() ? "system:fulfilment" : actorId.trim();
    }

    @Override
    public Optional<InvoiceSummary> findInvoiceSummaryByShipmentId(UUID tenantId, UUID shipmentId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> invoiceRepository
                        .findByShipmentId(tenantId, shipmentId)
                        .map(inv -> new InvoiceSummary(inv.id(), inv.invoiceNumber())));
    }

    private String buildInvoiceSnapshotJson(
            Order order,
            SettleDispatchCommand command,
            GstRegistrationType docGstType,
            TenantTaxSettings taxSettings,
            PublicTenantProfile profile,
            StockLocationAddress originAddress,
            JsonNode orderPolicy,
            Instant issuedAt) {
        InvoiceSellerSnapshot seller = buildSellerSnapshot(docGstType, taxSettings, profile, originAddress);
        InvoicePartySnapshot shippingParty = parseParty(order.addressSnapshotJson());
        InvoicePartySnapshot billingParty = parseBillingParty(order.addressSnapshotJson(), order.contactSnapshotJson());

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("orderDisplayNumber", order.displayNumber().value());
        root.put("paymentMethod", order.paymentMethod().name());
        root.put("carrier", command.carrier());
        root.put("trackingNumber", command.trackingNumber());
        root.put("placeOfSupplyStateCode", shippingParty.stateCode());
        root.put("supplyType", orderPolicy.path("supplyType").asString(""));
        root.put("issuedAt", issuedAt.toString());
        root.put("seller", seller);
        root.put("billingAddress", billingParty);
        root.put("shippingAddress", shippingParty);
        try {
            return jsonMapper.writeValueAsString(root);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed serializing invoice snapshot JSON", ex);
        }
    }

    private static InvoiceSellerSnapshot buildSellerSnapshot(
            GstRegistrationType docGstType,
            TenantTaxSettings taxSettings,
            PublicTenantProfile profile,
            StockLocationAddress originAddress) {
        String legalName = resolveSellerLegalName(profile);
        String effectiveGstin = docGstType == GstRegistrationType.UNREGISTERED ? null : taxSettings.gstin();
        String supportEmail = profile == null ? null : profile.supportEmail();
        String supportPhone = profile == null ? null : profile.supportPhone();
        if (originAddress == null) {
            return new InvoiceSellerSnapshot(
                    legalName,
                    docGstType.name(),
                    effectiveGstin,
                    taxSettings.registeredStateCode(),
                    null,
                    null,
                    null,
                    null,
                    taxSettings.registeredStateCode(),
                    null,
                    "IN",
                    supportEmail,
                    supportPhone);
        }
        return new InvoiceSellerSnapshot(
                legalName,
                docGstType.name(),
                effectiveGstin,
                taxSettings.registeredStateCode(),
                originAddress.code(),
                originAddress.addressLine1(),
                originAddress.addressLine2(),
                originAddress.city(),
                originAddress.stateCode(),
                originAddress.postalCode(),
                originAddress.countryCode(),
                supportEmail,
                supportPhone);
    }

    private static String resolveSellerLegalName(PublicTenantProfile profile) {
        if (profile == null) {
            return "Merchant";
        }
        if (profile.legalName() != null && !profile.legalName().isBlank()) {
            return profile.legalName();
        }
        return profile.displayName();
    }

    private static GstRegistrationType resolvePurchaseGstType(JsonNode policy, TenantTaxSettings current) {
        String raw = policy.path("gstRegistrationType").asString("");
        if (!raw.isBlank()) {
            try {
                return GstRegistrationType.valueOf(raw);
            } catch (IllegalArgumentException ignored) {
                // Fall back to current settings below.
            }
        }
        return current.gstRegistrationType();
    }

    private InvoicePartySnapshot parseParty(String addressJson) {
        JsonNode addr = readJsonTree(addressJson);
        return new InvoicePartySnapshot(
                textOrNull(addr, "recipientName"),
                textOrNull(addr, "phone"),
                textOrNull(addr, "line1"),
                textOrNull(addr, "line2"),
                textOrNull(addr, "city"),
                textOrNull(addr, "stateCode"),
                textOrNull(addr, "postalCode"),
                textOrNull(addr, "country"));
    }

    private InvoicePartySnapshot parseBillingParty(String addressJson, String contactJson) {
        InvoicePartySnapshot base = parseParty(addressJson);
        JsonNode contact = readJsonTree(contactJson);
        String name = textOrNull(contact, "recipientName");
        String phone = textOrNull(contact, "phone");
        return new InvoicePartySnapshot(
                name != null ? name : base.recipientName(),
                phone != null ? phone : base.phone(),
                base.line1(),
                base.line2(),
                base.city(),
                base.stateCode(),
                base.postalCode(),
                base.country());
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

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.path(field);
        if (child.isMissingNode() || child.isNull()) {
            return null;
        }
        String text = child.asString("");
        return text.isBlank() ? null : text;
    }
}
