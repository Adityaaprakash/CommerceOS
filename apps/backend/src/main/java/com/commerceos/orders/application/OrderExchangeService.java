package com.commerceos.orders.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.ExchangeAddonLine;
import com.commerceos.catalog.application.CatalogReadFacade.ExchangeTargetVariantInfo;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.StockLocationSummary;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationConfiguredLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveAndAllocateOutcome;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.orders.application.OrderExchangeDtos.CreateExchangeRequest;
import com.commerceos.orders.application.OrderExchangeDtos.ExchangeResponse;
import com.commerceos.orders.application.OrderIdempotencyPort.IdempotencyBeginOutcome;
import com.commerceos.orders.domain.Exchange;
import com.commerceos.orders.domain.ExchangeStatus;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderNumber;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.domain.OrderStatusHistoryEntry;
import com.commerceos.orders.domain.ReturnItem;
import com.commerceos.orders.domain.ReturnRequest;
import com.commerceos.orders.domain.ReturnRequestStatus;
import com.commerceos.orders.domain.ReturnResolution;
import com.commerceos.orders.domain.ReturnResolutionObligation;
import com.commerceos.orders.domain.ReturnResolutionObligationStatus;
import com.commerceos.orders.internal.persistence.ExchangeJdbcRepository;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.orders.internal.persistence.ReturnRequestJdbcRepository;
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
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authoritative PostgreSQL equal-price exchange orchestrator. Enforces strict return/obligation
 * locks before reserving fresh replacement stock and creating a linked zero-total replacement
 * order, or transitioning the obligation to {@code REFUND_FALLBACK_PENDING} when replacement
 * inventory is unavailable.
 */
@Service
public class OrderExchangeService {

    private static final String OP_EXCHANGE_CREATE = "ORDER_EXCHANGE_CREATE";
    private static final Duration IDEMPOTENCY_TTL = Duration.ofDays(7);
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final OrderIdempotencyPort orderIdempotencyPort;
    private final MerchantAuthorizationGuard merchantAuthorizationGuard;
    private final InventoryReservationPort inventoryReservationPort;
    private final InventoryReadFacade inventoryReadFacade;
    private final CatalogReadFacade catalogReadFacade;
    private final TenantDirectory tenantDirectory;
    private final OrderJdbcRepository orderRepository;
    private final SequenceCounterJdbcRepository sequenceRepository;
    private final ReturnRequestJdbcRepository returnRepository;
    private final ExchangeJdbcRepository exchangeRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public OrderExchangeService(
            OrderPaymentAccessPort orderPaymentAccessPort,
            OrderIdempotencyPort orderIdempotencyPort,
            MerchantAuthorizationGuard merchantAuthorizationGuard,
            InventoryReservationPort inventoryReservationPort,
            InventoryReadFacade inventoryReadFacade,
            CatalogReadFacade catalogReadFacade,
            TenantDirectory tenantDirectory,
            OrderJdbcRepository orderRepository,
            SequenceCounterJdbcRepository sequenceRepository,
            ReturnRequestJdbcRepository returnRepository,
            ExchangeJdbcRepository exchangeRepository,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            JsonMapper jsonMapper,
            Clock clock) {
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.orderIdempotencyPort =
                Objects.requireNonNull(orderIdempotencyPort, "orderIdempotencyPort must not be null");
        this.merchantAuthorizationGuard =
                Objects.requireNonNull(merchantAuthorizationGuard, "merchantAuthorizationGuard must not be null");
        this.inventoryReservationPort =
                Objects.requireNonNull(inventoryReservationPort, "inventoryReservationPort must not be null");
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade, "inventoryReadFacade must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.sequenceRepository = Objects.requireNonNull(sequenceRepository, "sequenceRepository must not be null");
        this.returnRepository = Objects.requireNonNull(returnRepository, "returnRepository must not be null");
        this.exchangeRepository = Objects.requireNonNull(exchangeRepository, "exchangeRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ExchangeResponse createShopperExchange(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID returnRequestId,
            List<String> guestOrderTokens,
            String rawIdempotencyKey,
            CreateExchangeRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(returnRequestId, "returnRequestId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        String cleanKey = validateIdempotencyKey(rawIdempotencyKey);
        return executeExchangeCreation(
                tenantId, returnRequestId, cleanKey, request, false, actor, guestOrderTokens, null);
    }

    public ExchangeResponse createMerchantExchange(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID returnRequestId,
            String rawIdempotencyKey,
            CreateExchangeRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(returnRequestId, "returnRequestId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        UUID merchantId = merchantAuthorizationGuard
                .requirePermission(actor, tenantId, WorkspacePermission.ORDER_CANCEL_APPROVE)
                .merchantUserId();
        String cleanKey = validateIdempotencyKey(rawIdempotencyKey);
        return executeExchangeCreation(
                tenantId, returnRequestId, cleanKey, request, true, actor, List.of(), merchantId);
    }

    public List<ExchangeResponse> listForOrder(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, List<String> guestOrderTokens) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            orderPaymentAccessPort.authorizeAndInspectForPayment(
                    actor, tenantId, orderId, guestOrderTokens, Duration.ZERO, false);
            return exchangeRepository.findByOriginalOrderId(tenantId, orderId).stream()
                    .map(ex -> toResponse(tenantId, ex, false))
                    .toList();
        });
    }

    public List<ExchangeResponse> merchantList(AuthenticatedActor actor, UUID tenantId) {
        merchantAuthorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> exchangeRepository.findByTenant(tenantId).stream()
                        .map(ex -> toResponse(tenantId, ex, false))
                        .toList());
    }

    public ExchangeResponse merchantGet(AuthenticatedActor actor, UUID tenantId, UUID exchangeId) {
        merchantAuthorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Exchange ex = exchangeRepository
                    .findById(tenantId, exchangeId)
                    .orElseThrow(() -> CommerceOsException.notFound("Exchange was not found."));
            return toResponse(tenantId, ex, false);
        });
    }

    public void markExchangeCompletedInTx(UUID tenantId, UUID exchangeId, Instant now) {
        if (exchangeId == null) {
            return;
        }
        Exchange ex = exchangeRepository.lockByIdForUpdate(tenantId, exchangeId).orElse(null);
        if (ex == null || ex.status() != ExchangeStatus.REPLACEMENT_CREATED) {
            return;
        }
        if (exchangeRepository.updateStatus(
                        tenantId,
                        exchangeId,
                        ex.version(),
                        ExchangeStatus.REPLACEMENT_CREATED,
                        ExchangeStatus.COMPLETED,
                        now,
                        now)
                != 1) {
            throw CommerceOsException.conflict("Concurrent exchange modification prevented completion.");
        }
        returnRepository
                .lockObligationByIdForUpdate(tenantId, ex.returnResolutionObligationId())
                .filter(obl -> obl.status() == ReturnResolutionObligationStatus.EXCHANGE_CREATED)
                .ifPresent(obl -> returnRepository.updateObligationStatus(
                        tenantId,
                        obl.id(),
                        ReturnResolutionObligationStatus.EXCHANGE_CREATED,
                        ReturnResolutionObligationStatus.RESOLVED,
                        exchangeId,
                        now,
                        now));
    }

    public void rollbackUndispatchedReplacementExchangeInTx(
            UUID tenantId, UUID exchangeId, ActorType actorType, String actorId, Instant now) {
        if (exchangeId == null) {
            return;
        }
        Exchange ex = exchangeRepository.lockByIdForUpdate(tenantId, exchangeId).orElse(null);
        if (ex == null || ex.status() != ExchangeStatus.REPLACEMENT_CREATED) {
            return;
        }
        if (exchangeRepository.updateStatus(
                        tenantId,
                        exchangeId,
                        ex.version(),
                        ExchangeStatus.REPLACEMENT_CREATED,
                        ExchangeStatus.CANCELLED,
                        now,
                        now)
                != 1) {
            throw CommerceOsException.conflict("Concurrent exchange update prevented cancellation.");
        }
        returnRepository.lockByIdForUpdate(tenantId, ex.returnRequestId());
        orderRepository.decrementItemReplacementQty(
                tenantId, ex.originalOrderId(), ex.originalOrderItemId(), ex.quantity());
        ReturnResolutionObligation obl = returnRepository
                .lockObligationByIdForUpdate(tenantId, ex.returnResolutionObligationId())
                .orElseThrow();
        if (obl.status() == ReturnResolutionObligationStatus.EXCHANGE_CREATED) {
            returnRepository.updateObligationStatus(
                    tenantId,
                    obl.id(),
                    ReturnResolutionObligationStatus.EXCHANGE_CREATED,
                    ReturnResolutionObligationStatus.PENDING,
                    null,
                    null,
                    now);
        }
        returnRepository.restoreResolutionPending(tenantId, ex.returnRequestId(), now);
        recordSimpleAudit(
                tenantId,
                actorType,
                actorId,
                "orders.exchange_cancelled",
                ex.id(),
                Map.of(
                        "exchangeId", ex.id().toString(),
                        "originalOrderId", ex.originalOrderId().toString()),
                now);
    }

    private ExchangeResponse executeExchangeCreation(
            UUID tenantId,
            UUID returnRequestId,
            String cleanKey,
            CreateExchangeRequest request,
            boolean merchantFlow,
            AuthenticatedActor actor,
            List<String> guestOrderTokens,
            UUID merchantId) {
        String keyHash = sha256(cleanKey);
        String requestHash = canonicalRequestHash(returnRequestId, request);
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            if (merchantFlow) {
                merchantAuthorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                        tenantId, merchantId, WorkspacePermission.ORDER_CANCEL_APPROVE);
            }
            ReturnRequest lockedRequest = lockReturnRequest(tenantId, returnRequestId);
            String actorScope = authorizeAndResolveActorScope(
                    tenantId, lockedRequest.orderId(), merchantFlow, actor, guestOrderTokens, merchantId);
            String actorId = merchantFlow
                    ? merchantId.toString()
                    : (actor == null
                            ? "guest:" + lockedRequest.orderId()
                            : actor.userId().toString());
            ActorType actorType = merchantFlow ? ActorType.MERCHANT_USER : ActorType.SHOPPER;

            orderIdempotencyPort.acquireOperationLock(tenantId, actorScope, OP_EXCHANGE_CREATE, keyHash);
            Instant now = clock.instant();
            IdempotencyBeginOutcome idem = orderIdempotencyPort.beginOrReplay(
                    tenantId, actorScope, OP_EXCHANGE_CREATE, keyHash, requestHash, now, IDEMPOTENCY_TTL);
            if (idem.replayed()) {
                Exchange existing = exchangeRepository
                        .findById(tenantId, idem.existingResourceId())
                        .orElseThrow(() -> CommerceOsException.notFound("Exchange record was not found."));
                return toResponse(tenantId, existing, true);
            }

            Order originalOrder = orderRepository
                    .lockByIdForUpdate(tenantId, lockedRequest.orderId())
                    .orElseThrow(() -> CommerceOsException.notFound("Original order was not found."));
            List<OrderItem> originalOrderItems =
                    orderRepository.lockItemsByOrderIdForUpdate(tenantId, originalOrder.id());
            List<ReturnItem> returnItems = returnRepository.lockItemsForUpdate(tenantId, returnRequestId);
            ReturnItem returnItem = findReturnItem(returnItems, request.returnItemId());
            OrderItem originalOrderItem = findOrderItem(originalOrderItems, returnItem.orderItemId());
            ReturnResolutionObligation obligation = lockAndValidateObligation(
                    tenantId, lockedRequest, returnItem, originalOrderItem, request.quantity());

            int quantity = returnItem.inspectedQty();
            TargetExchangeSpec targetSpec =
                    validateTargetAndEqualPrice(tenantId, originalOrder, originalOrderItem, request);

            UUID exchangeId = UUID.randomUUID();
            UUID replacementOrderId = UUID.randomUUID();
            UUID replacementOrderItemId = UUID.randomUUID();
            UUID originLocationId = resolveOriginLocationId(tenantId, originalOrder);

            ReserveAndAllocateOutcome stockOutcome =
                    inventoryReservationPort.reserveAndAllocateDirectIfAvailable(new ReserveStockCommand(
                            tenantId,
                            "exchange-replacement:" + exchangeId,
                            null,
                            originLocationId,
                            null,
                            actorType,
                            actorId,
                            "Fresh replacement stock allocation for exchange " + exchangeId,
                            List.of(),
                            List.of(new ReservationConfiguredLineInput(
                                    targetSpec.info().productId(),
                                    targetSpec.info().variantId(),
                                    originLocationId,
                                    quantity,
                                    targetSpec.selections(),
                                    true,
                                    null))));

            if (stockOutcome instanceof ReserveAndAllocateOutcome.InsufficientStock shortfall) {
                return handleStockUnavailableFallback(
                        tenantId,
                        exchangeId,
                        lockedRequest,
                        returnItem,
                        obligation,
                        originalOrderItem,
                        targetSpec,
                        quantity,
                        cleanKey,
                        requestHash,
                        shortfall,
                        actorType,
                        actorId,
                        idem.recordId(),
                        now);
            }

            ReserveAndAllocateOutcome.Allocated allocated = (ReserveAndAllocateOutcome.Allocated) stockOutcome;
            return finalizeReplacementOrderExchange(
                    tenantId,
                    exchangeId,
                    replacementOrderId,
                    replacementOrderItemId,
                    lockedRequest,
                    returnItem,
                    obligation,
                    originalOrder,
                    originalOrderItem,
                    targetSpec,
                    quantity,
                    cleanKey,
                    requestHash,
                    allocated,
                    actorType,
                    actorId,
                    idem.recordId());
        });
    }

    private ExchangeResponse handleStockUnavailableFallback(
            UUID tenantId,
            UUID exchangeId,
            ReturnRequest returnRequest,
            ReturnItem returnItem,
            ReturnResolutionObligation obligation,
            OrderItem originalOrderItem,
            TargetExchangeSpec targetSpec,
            int quantity,
            String operationKey,
            String requestHash,
            ReserveAndAllocateOutcome.InsufficientStock shortfall,
            ActorType actorType,
            String actorId,
            UUID idempotencyRecordId,
            Instant now) {
        String safeReason = shortfall.safeReason() != null
                ? shortfall.safeReason()
                : "Replacement inventory unavailable; refund fallback eligible.";
        Exchange fallbackExchange = new Exchange(
                exchangeId,
                tenantId,
                returnRequest.id(),
                returnItem.id(),
                obligation.id(),
                returnRequest.orderId(),
                originalOrderItem.id(),
                null,
                originalOrderItem.variantId(),
                targetSpec.info().variantId(),
                quantity,
                ExchangeStatus.STOCK_UNAVAILABLE_REFUND_FALLBACK,
                operationKey,
                requestHash,
                safeReason,
                actorId,
                now,
                null,
                1L,
                now,
                now);
        exchangeRepository.insert(fallbackExchange);
        if (returnRepository.updateObligationStatus(
                        tenantId,
                        obligation.id(),
                        ReturnResolutionObligationStatus.PENDING,
                        ReturnResolutionObligationStatus.REFUND_FALLBACK_PENDING,
                        exchangeId,
                        null,
                        now)
                != 1) {
            throw CommerceOsException.conflict("Return resolution obligation is no longer available for fallback.");
        }
        orderIdempotencyPort.markCompleted(tenantId, idempotencyRecordId, exchangeId, now);
        recordExchangeAuditAndOutbox(
                fallbackExchange,
                actorType,
                actorId,
                "orders.exchange_stock_unavailable_fallback",
                "orders.exchange.stock_unavailable_fallback.v1",
                now);
        return toResponse(tenantId, fallbackExchange, false);
    }

    private ExchangeResponse finalizeReplacementOrderExchange(
            UUID tenantId,
            UUID exchangeId,
            UUID replacementOrderId,
            UUID replacementOrderItemId,
            ReturnRequest returnRequest,
            ReturnItem returnItem,
            ReturnResolutionObligation obligation,
            Order originalOrder,
            OrderItem originalOrderItem,
            TargetExchangeSpec targetSpec,
            int quantity,
            String operationKey,
            String requestHash,
            ReserveAndAllocateOutcome.Allocated allocated,
            ActorType actorType,
            String actorId,
            UUID idempotencyRecordId) {
        Instant dbNow = orderRepository.dbClockNow(tenantId);
        TenantRecord tenant = tenantDirectory
                .findTenantById(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
        int fiscalYear =
                ZonedDateTime.ofInstant(dbNow, ZoneId.of(tenant.timezone())).getYear();
        OrderNumber displayNumber = sequenceRepository.nextOrderDisplayNumber(tenantId, fiscalYear, dbNow);

        Order replacementOrder = Order.createReplacementOrder(
                replacementOrderId,
                tenantId,
                displayNumber,
                originalOrder,
                exchangeId,
                allocated.reservation().reservationId(),
                allocated.reservation().expiresAt(),
                dbNow);
        OrderItem replacementItem = buildReplacementOrderItem(
                tenantId, replacementOrderId, replacementOrderItemId, originalOrderItem, targetSpec, quantity, dbNow);
        List<OrderItemAddon> replacementAddons =
                buildReplacementAddons(tenantId, replacementOrderItemId, targetSpec.info(), quantity, dbNow);

        orderRepository.insertOrder(replacementOrder);
        orderRepository.insertOrderItems(tenantId, List.of(replacementItem));
        if (!replacementAddons.isEmpty()) {
            orderRepository.insertOrderItemAddons(tenantId, replacementAddons);
        }
        inventoryReservationPort.attachOrderToAllocatedGroup(
                tenantId, allocated.reservation().reservationId(), replacementOrderId, replacementOrderItemId, dbNow);
        String correlationId = MDC.get("correlationId");
        orderRepository.insertStatusHistory(new OrderStatusHistoryEntry(
                UUID.randomUUID(),
                tenantId,
                replacementOrderId,
                null,
                OrderStatus.CONFIRMED,
                actorId,
                actorType,
                "Zero-total equal-price replacement order for exchange " + exchangeId,
                dbNow,
                correlationId));

        if (orderRepository.incrementItemReplacementQty(tenantId, originalOrder.id(), originalOrderItem.id(), quantity)
                != 1) {
            throw CommerceOsException.conflict("Order item is no longer eligible for exchange replacement.");
        }

        Exchange createdExchange = new Exchange(
                exchangeId,
                tenantId,
                returnRequest.id(),
                returnItem.id(),
                obligation.id(),
                originalOrder.id(),
                originalOrderItem.id(),
                replacementOrderId,
                originalOrderItem.variantId(),
                targetSpec.info().variantId(),
                quantity,
                ExchangeStatus.REPLACEMENT_CREATED,
                operationKey,
                requestHash,
                null,
                actorId,
                dbNow,
                dbNow,
                1L,
                dbNow,
                dbNow);
        exchangeRepository.insert(createdExchange);

        if (returnRepository.updateObligationStatus(
                        tenantId,
                        obligation.id(),
                        ReturnResolutionObligationStatus.PENDING,
                        ReturnResolutionObligationStatus.EXCHANGE_CREATED,
                        exchangeId,
                        dbNow,
                        dbNow)
                != 1) {
            throw CommerceOsException.conflict("Return resolution obligation was resolved concurrently.");
        }
        List<ReturnResolutionObligation> allObligations =
                returnRepository.findObligationsByRequestId(tenantId, returnRequest.id());
        if (allObligations.stream()
                .allMatch(o -> o.status() == ReturnResolutionObligationStatus.EXCHANGE_CREATED
                        || o.status() == ReturnResolutionObligationStatus.RESOLVED)) {
            returnRepository.markResolved(tenantId, returnRequest.id(), "exchange:" + exchangeId, dbNow);
        }

        orderIdempotencyPort.markCompleted(tenantId, idempotencyRecordId, exchangeId, dbNow);
        recordExchangeAuditAndOutbox(
                createdExchange, actorType, actorId, "orders.exchange_created", "orders.exchange.created.v1", dbNow);
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "ORDER",
                replacementOrderId.toString(),
                1L,
                "orders.confirmed.v1",
                1,
                Map.of(
                        "orderId", replacementOrderId.toString(),
                        "displayNumber", displayNumber.value(),
                        "parentOrderId", originalOrder.id().toString(),
                        "exchangeId", exchangeId.toString(),
                        "grandTotalPaise", 0L),
                dbNow,
                null));
        return toResponse(tenantId, createdExchange, displayNumber.value(), false);
    }

    private OrderItem buildReplacementOrderItem(
            UUID tenantId,
            UUID replacementOrderId,
            UUID replacementOrderItemId,
            OrderItem originalOrderItem,
            TargetExchangeSpec targetSpec,
            int quantity,
            Instant now) {
        String optionsJson;
        try {
            optionsJson = jsonMapper.writeValueAsString(Map.of(
                    "optionSignature",
                    targetSpec.info().optionSignature() == null
                            ? ""
                            : targetSpec.info().optionSignature()));
        } catch (RuntimeException ex) {
            optionsJson = "{}";
        }
        return new OrderItem(
                replacementOrderItemId,
                tenantId,
                replacementOrderId,
                targetSpec.info().productId(),
                targetSpec.info().variantId(),
                "exchange:" + replacementOrderItemId,
                targetSpec.info().productSlug(),
                targetSpec.info().sku(),
                targetSpec.info().productTitle(),
                targetSpec.info().optionSignature(),
                optionsJson,
                targetSpec.info().hsnCode(),
                targetSpec.info().taxClassName(),
                originalOrderItem.taxRuleId(),
                originalOrderItem.taxRuleVersion(),
                originalOrderItem.gstRateBps(),
                false,
                quantity,
                quantity,
                0,
                0,
                0,
                0,
                0,
                0,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                !targetSpec.selections().isEmpty(),
                now);
    }

    private static List<OrderItemAddon> buildReplacementAddons(
            UUID tenantId, UUID replacementOrderItemId, ExchangeTargetVariantInfo info, int quantity, Instant now) {
        List<ExchangeAddonLine> selections = info.addons();
        if (selections == null || selections.isEmpty()) {
            return List.of();
        }
        List<OrderItemAddon> addons = new ArrayList<>(selections.size());
        for (ExchangeAddonLine sel : selections) {
            addons.add(new OrderItemAddon(
                    UUID.randomUUID(),
                    tenantId,
                    replacementOrderItemId,
                    sel.addonId(),
                    sel.code(),
                    OrderAddonType.valueOf(sel.typeName()),
                    sel.labelSnapshot(),
                    sel.normalizedValue(),
                    info.configurationHash(),
                    quantity,
                    0L,
                    0L,
                    sel.componentVariantId(),
                    sel.componentVariantId() == null ? 0 : 1,
                    now));
        }
        return List.copyOf(addons);
    }

    private TargetExchangeSpec validateTargetAndEqualPrice(
            UUID tenantId, Order originalOrder, OrderItem originalOrderItem, CreateExchangeRequest request) {
        List<AddonSelectionInput> selections =
                resolveEffectiveSelections(tenantId, originalOrder.id(), originalOrderItem, request.addonSelections());
        ExchangeTargetVariantInfo info = catalogReadFacade.inspectAndValidateExchangeTarget(
                tenantId, request.targetVariantId(), originalOrder.currency(), selections);
        if (info.configuredUnitPricePaise() != originalOrderItem.configuredUnitPricePaise()) {
            throw CommerceOsException.conflict(
                    "Equal-price exchanges only: target item price differs from original order item price.");
        }
        return new TargetExchangeSpec(info, selections);
    }

    private List<AddonSelectionInput> resolveEffectiveSelections(
            UUID tenantId,
            UUID originalOrderId,
            OrderItem originalOrderItem,
            List<AddonSelectionInput> requestedSelections) {
        if (requestedSelections != null && !requestedSelections.isEmpty()) {
            return requestedSelections;
        }
        if (!originalOrderItem.hasAddons()) {
            return List.of();
        }
        List<OrderItemAddon> originalAddons = orderRepository.findAddonsByOrderId(tenantId, originalOrderId).stream()
                .filter(a -> a.orderItemId().equals(originalOrderItem.id()))
                .filter(a -> a.addonDefinitionId() != null)
                .toList();
        return originalAddons.stream()
                .map(a -> new AddonSelectionInput(a.addonDefinitionId(), a.inputValue()))
                .toList();
    }

    private ReturnResolutionObligation lockAndValidateObligation(
            UUID tenantId,
            ReturnRequest request,
            ReturnItem returnItem,
            OrderItem orderItem,
            Integer requestedQuantity) {
        if (request.status() != ReturnRequestStatus.RESOLUTION_PENDING
                && request.status() != ReturnRequestStatus.RESOLVED) {
            throw CommerceOsException.conflict(
                    "Return request must finish physical inspection before exchange creation.");
        }
        if (returnItem.inspectedQty() <= 0 || returnItem.inspectedQty() != returnItem.approvedQty()) {
            throw CommerceOsException.conflict("Return item is not completely inspected for exchange resolution.");
        }
        if (requestedQuantity != null && requestedQuantity != returnItem.inspectedQty()) {
            throw CommerceOsException.conflict("Exchange quantity must match the inspected return item quantity.");
        }
        ReturnResolutionObligation obligation = returnRepository
                .lockObligationByReturnItemIdForUpdate(tenantId, returnItem.id())
                .orElseThrow(() -> CommerceOsException.conflict("Return item has no finalized resolution obligation."));
        if (obligation.requestedResolution() != ReturnResolution.EXCHANGE) {
            throw CommerceOsException.conflict("Return obligation is not designated for exchange.");
        }
        if (obligation.status() != ReturnResolutionObligationStatus.PENDING) {
            throw CommerceOsException.conflict(
                    "Return obligation is no longer pending exchange (" + obligation.status() + ").");
        }
        if (orderItem.replacementQty() + returnItem.inspectedQty() > orderItem.returnedQty()) {
            throw CommerceOsException.conflict("Exchange quantity exceeds returned order item allowance.");
        }
        return obligation;
    }

    private String authorizeAndResolveActorScope(
            UUID tenantId,
            UUID orderId,
            boolean merchantFlow,
            AuthenticatedActor actor,
            List<String> guestOrderTokens,
            UUID merchantId) {
        if (merchantFlow) {
            return "MERCHANT_USER:" + merchantId;
        }
        return orderPaymentAccessPort
                .authorizeAndInspectForPayment(actor, tenantId, orderId, guestOrderTokens, Duration.ZERO, false)
                .actorScope();
    }

    private ReturnRequest lockReturnRequest(UUID tenantId, UUID returnRequestId) {
        return returnRepository
                .lockByIdForUpdate(tenantId, returnRequestId)
                .orElseThrow(() -> CommerceOsException.notFound("Return request was not found."));
    }

    private static ReturnItem findReturnItem(List<ReturnItem> items, UUID returnItemId) {
        return items.stream()
                .filter(i -> i.id().equals(returnItemId))
                .findFirst()
                .orElseThrow(() -> CommerceOsException.notFound("Return item was not found."));
    }

    private static OrderItem findOrderItem(List<OrderItem> items, UUID orderItemId) {
        return items.stream()
                .filter(i -> i.id().equals(orderItemId))
                .findFirst()
                .orElseThrow(() -> CommerceOsException.notFound("Original order item was not found."));
    }

    private UUID resolveOriginLocationId(UUID tenantId, Order originalOrder) {
        if (originalOrder.policySnapshotJson() != null
                && !originalOrder.policySnapshotJson().isBlank()) {
            try {
                JsonNode policy = jsonMapper.readTree(originalOrder.policySnapshotJson());
                JsonNode node = policy.path("originLocationId");
                if (!node.isMissingNode()
                        && !node.isNull()
                        && !node.asString("").isBlank()) {
                    return UUID.fromString(node.asString(""));
                }
            } catch (RuntimeException ignored) {
                // Fall back to active location below.
            }
        }
        return inventoryReadFacade
                .findActiveStockLocation(tenantId)
                .map(StockLocationSummary::id)
                .orElseThrow(() -> CommerceOsException.conflict("Active merchant stock origin is not configured."));
    }

    private void recordExchangeAuditAndOutbox(
            Exchange exchange,
            ActorType actorType,
            String actorId,
            String auditAction,
            String outboxEventType,
            Instant now) {
        Map<String, Object> metadata = Map.of(
                "exchangeId", exchange.id().toString(),
                "returnRequestId", exchange.returnRequestId().toString(),
                "returnItemId", exchange.returnItemId().toString(),
                "originalOrderId", exchange.originalOrderId().toString(),
                "replacementOrderId",
                        exchange.replacementOrderId() == null
                                ? ""
                                : exchange.replacementOrderId().toString(),
                "status", exchange.status().name());
        recordSimpleAudit(exchange.tenantId(), actorType, actorId, auditAction, exchange.id(), metadata, now);
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                exchange.tenantId(),
                UUID.randomUUID(),
                "EXCHANGE",
                exchange.id().toString(),
                exchange.version(),
                outboxEventType,
                1,
                metadata,
                now,
                null));
    }

    private void recordSimpleAudit(
            UUID tenantId,
            ActorType actorType,
            String actorId,
            String action,
            UUID entityId,
            Map<String, Object> metadata,
            Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                actorType,
                null,
                action,
                "exchange:" + entityId,
                AuditResult.SUCCESS,
                metadata,
                now,
                MDC.get("correlationId")));
    }

    private ExchangeResponse toResponse(UUID tenantId, Exchange ex, boolean replay) {
        String displayNumber = null;
        if (ex.replacementOrderId() != null) {
            displayNumber = orderRepository
                    .findById(tenantId, ex.replacementOrderId())
                    .map(o -> o.displayNumber().value())
                    .orElse(null);
        }
        return toResponse(tenantId, ex, displayNumber, replay);
    }

    private static ExchangeResponse toResponse(
            UUID tenantId, Exchange ex, String replacementDisplayNumber, boolean replay) {
        boolean fallback = ex.status() == ExchangeStatus.STOCK_UNAVAILABLE_REFUND_FALLBACK;
        return new ExchangeResponse(
                ex.id(),
                ex.returnRequestId(),
                ex.returnItemId(),
                ex.returnResolutionObligationId(),
                ex.originalOrderId(),
                ex.originalOrderItemId(),
                ex.replacementOrderId(),
                replacementDisplayNumber,
                ex.sourceVariantId(),
                ex.targetVariantId(),
                ex.quantity(),
                ex.status(),
                fallback,
                fallback,
                ex.fallbackReason(),
                replay,
                ex.createdAt(),
                ex.updatedAt());
    }

    private static String validateIdempotencyKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank() || rawKey.trim().length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw CommerceOsException.conflict("Valid Idempotency-Key header is required.");
        }
        return rawKey.trim();
    }

    private static String canonicalRequestHash(UUID returnRequestId, CreateExchangeRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append(returnRequestId)
                .append('|')
                .append(request.returnItemId())
                .append('|')
                .append(request.targetVariantId())
                .append('|')
                .append(request.quantity() == null ? "AUTO" : request.quantity());
        if (request.addonSelections() != null && !request.addonSelections().isEmpty()) {
            request.addonSelections().stream()
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(AddonSelectionInput::addonId))
                    .forEach(sel -> sb.append('|')
                            .append(sel.addonId())
                            .append('=')
                            .append(sel.inputValue() == null ? "" : sel.inputValue()));
        }
        return sha256(sb.toString());
    }

    private static String sha256(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record TargetExchangeSpec(ExchangeTargetVariantInfo info, List<AddonSelectionInput> selections) {}
}
