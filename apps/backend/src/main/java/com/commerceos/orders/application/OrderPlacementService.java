package com.commerceos.orders.application;

import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderNumber;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.domain.OrderStatusHistoryEntry;
import com.commerceos.orders.internal.config.OrderProperties;
import com.commerceos.orders.internal.persistence.OrderCursorCodec;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.orders.internal.persistence.SequenceCounterJdbcRepository;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Application service persisting immutable commercial orders, line items, add-on snapshots,
 * initial status history, atomic tenant order numbers, and safe audit/outbox entries inside the
 * caller's active transaction.
 */
@Service
public class OrderPlacementService implements OrderPlacementPort {

    private static final String EVENT_ORDER_CREATED = "orders.created.v1";

    private final OrderJdbcRepository orderRepository;
    private final SequenceCounterJdbcRepository sequenceRepository;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final OrderCursorCodec cursorCodec;
    private final OrderProperties orderProperties;

    public OrderPlacementService(
            OrderJdbcRepository orderRepository,
            SequenceCounterJdbcRepository sequenceRepository,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            OrderCursorCodec cursorCodec,
            OrderProperties orderProperties) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.sequenceRepository = Objects.requireNonNull(sequenceRepository, "sequenceRepository must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.orderProperties = Objects.requireNonNull(orderProperties, "orderProperties must not be null");
    }

    @Override
    public String deriveGuestOrderToken(UUID tenantId, UUID orderId, String idempotencyKeyHash) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        if (idempotencyKeyHash == null || idempotencyKeyHash.isBlank()) {
            throw new IllegalArgumentException("idempotencyKeyHash must not be blank");
        }
        return cursorCodec.hmacGuestHex("guest-order-token|" + tenantId + "|" + orderId + "|" + idempotencyKeyHash);
    }

    @Override
    public String hashGuestOrderToken(UUID tenantId, UUID orderId, String rawGuestOrderToken) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        if (rawGuestOrderToken == null || rawGuestOrderToken.isBlank()) {
            throw new IllegalArgumentException("rawGuestOrderToken must not be blank");
        }
        return cursorCodec.hmacGuestHex("guest-order-at-rest|" + tenantId + "|" + orderId + "|" + rawGuestOrderToken);
    }

    @Override
    public Duration guestOrderAccessTtl() {
        return orderProperties.guestOrderAccessTtl();
    }

    @Override
    public Duration idempotencyTtl() {
        return orderProperties.idempotencyTtl();
    }

    @Override
    public boolean verifyGuestOrderToken(UUID tenantId, Order order, String rawGuestOrderToken, Instant dbNow) {
        if (tenantId == null
                || order == null
                || rawGuestOrderToken == null
                || rawGuestOrderToken.isBlank()
                || dbNow == null) {
            return false;
        }
        if (!tenantId.equals(order.tenantId())
                || order.customerId() != null
                || order.guestAccessHash() == null
                || order.guestAccessExpiresAt() == null
                || !order.guestAccessExpiresAt().isAfter(dbNow)) {
            return false;
        }
        String candidateHash = hashGuestOrderToken(tenantId, order.id(), rawGuestOrderToken);
        return MessageDigest.isEqual(
                candidateHash.getBytes(StandardCharsets.UTF_8),
                order.guestAccessHash().getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public OrderRateLimitConfig orderRateLimitConfig() {
        var cfg = orderProperties.orderRateLimit();
        return new OrderRateLimitConfig(cfg.window(), cfg.maxRequestsPerIp(), cfg.outagePolicy());
    }

    @Override
    public CreatedOrderDraft createPendingPrepaidOrder(CreateOrderCommand command) {
        return createOrderDraft(command, false);
    }

    @Override
    public CreatedOrderDraft createPendingCodOrderDraft(CreateOrderCommand command) {
        return createOrderDraft(command, true);
    }

    private CreatedOrderDraft createOrderDraft(CreateOrderCommand command, boolean codOrder) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        TenantRecord tenant = tenantDirectory
                .findTenantById(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));
        Instant dbNow = orderRepository.dbClockNow(tenantId);
        int fiscalYear = resolveFiscalYear(tenant, dbNow);
        OrderNumber displayNumber = sequenceRepository.nextOrderDisplayNumber(tenantId, fiscalYear, dbNow);

        UUID orderId = command.orderId() != null ? command.orderId() : UUID.randomUUID();
        Order order = codOrder
                ? Order.createPendingCod(
                        orderId,
                        tenantId,
                        displayNumber,
                        command.customerId(),
                        command.quoteId(),
                        command.cartId(),
                        command.couponId(),
                        command.testOrder(),
                        command.guestAccessHash(),
                        command.guestAccessExpiresAt(),
                        command.contactSnapshotJson(),
                        command.addressSnapshotJson(),
                        command.policySnapshotJson(),
                        command.subtotalPaise(),
                        command.discountPaise(),
                        command.shippingPaise(),
                        command.shippingDiscountPaise(),
                        command.codFeePaise(),
                        command.taxablePaise(),
                        command.cgstPaise(),
                        command.sgstPaise(),
                        command.utgstPaise(),
                        command.igstPaise(),
                        command.taxPaise(),
                        command.grandTotalPaise(),
                        dbNow)
                : Order.createPendingPrepaid(
                        orderId,
                        tenantId,
                        displayNumber,
                        command.customerId(),
                        command.quoteId(),
                        command.cartId(),
                        command.couponId(),
                        command.testOrder(),
                        command.guestAccessHash(),
                        command.guestAccessExpiresAt(),
                        command.contactSnapshotJson(),
                        command.addressSnapshotJson(),
                        command.policySnapshotJson(),
                        command.subtotalPaise(),
                        command.discountPaise(),
                        command.shippingPaise(),
                        command.shippingDiscountPaise(),
                        command.taxablePaise(),
                        command.cgstPaise(),
                        command.sgstPaise(),
                        command.utgstPaise(),
                        command.igstPaise(),
                        command.taxPaise(),
                        command.grandTotalPaise(),
                        dbNow);

        List<OrderItem> items = new ArrayList<>(command.lines().size());
        List<OrderItemAddon> addons = new ArrayList<>();
        buildItemsAndAddons(order, command.lines(), dbNow, items, addons);

        orderRepository.insertOrder(order);
        orderRepository.insertOrderItems(tenantId, items);
        if (!addons.isEmpty()) {
            orderRepository.insertOrderItemAddons(tenantId, addons);
        }
        if (!codOrder) {
            orderRepository.insertStatusHistory(new OrderStatusHistoryEntry(
                    UUID.randomUUID(),
                    tenantId,
                    order.id(),
                    null,
                    OrderStatus.PENDING_PAYMENT,
                    command.actorId(),
                    command.actorType(),
                    "Prepaid order placed from validated checkout quote",
                    dbNow,
                    command.correlationId()));
        }

        return new CreatedOrderDraft(order, List.copyOf(items), List.copyOf(addons), dbNow);
    }

    @Override
    public Order finalizeOrderPlacement(FinalizeOrderCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        Instant now = orderRepository.dbClockNow(tenantId);
        int updated = orderRepository.attachReservations(
                tenantId,
                command.orderId(),
                command.stockReservationGroupId(),
                command.reservationExpiresAt(),
                command.couponRedemptionId(),
                now);
        if (updated != 1) {
            throw new IllegalStateException("Expected single order row update on finalize for " + command.orderId());
        }
        Order persisted = orderRepository
                .findById(tenantId, command.orderId())
                .orElseThrow(() -> new IllegalStateException("Order vanished inside active TX: " + command.orderId()));

        Map<String, Object> safeMeta = buildSafeOrderMetadata(persisted);
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                command.actorId(),
                command.actorType(),
                null,
                "ORDER_CREATED",
                "order:" + persisted.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                command.correlationId()));

        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "Order",
                persisted.id().toString(),
                persisted.version(),
                EVENT_ORDER_CREATED,
                1,
                safeMeta,
                now,
                null));

        return persisted;
    }

    private static void buildItemsAndAddons(
            Order order,
            List<OrderLineSnapshotInput> lineInputs,
            Instant createdAt,
            List<OrderItem> itemsOut,
            List<OrderItemAddon> addonsOut) {
        if (lineInputs == null || lineInputs.isEmpty()) {
            throw new IllegalArgumentException("At least one order line is required");
        }
        for (OrderLineSnapshotInput line : lineInputs) {
            UUID itemId = UUID.randomUUID();
            List<OrderAddonSnapshotInput> addonInputs = line.addons() == null ? List.of() : line.addons();
            itemsOut.add(new OrderItem(
                    itemId,
                    order.tenantId(),
                    order.id(),
                    line.productId(),
                    line.variantId(),
                    line.cartLineId(),
                    line.productSlugSnapshot(),
                    line.skuSnapshot(),
                    line.titleSnapshot(),
                    line.optionSignatureSnapshot(),
                    line.optionsSnapshotJson(),
                    line.hsnCode(),
                    line.taxClass(),
                    line.taxRuleId(),
                    line.taxRuleVersion(),
                    line.gstRateBps(),
                    line.codAllowedSnapshot(),
                    line.orderedQty(),
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                    line.unitPricePaise(),
                    line.addonUnitTotalPaise(),
                    line.configuredUnitPricePaise(),
                    line.addonTotalPaise(),
                    line.lineSubtotalPaise(),
                    line.discountPaise(),
                    line.taxablePaise(),
                    line.cgstPaise(),
                    line.sgstPaise(),
                    line.utgstPaise(),
                    line.igstPaise(),
                    line.shippingPaise(),
                    line.lineTotalPaise(),
                    !addonInputs.isEmpty(),
                    createdAt));

            for (OrderAddonSnapshotInput addon : addonInputs) {
                addonsOut.add(new OrderItemAddon(
                        UUID.randomUUID(),
                        order.tenantId(),
                        itemId,
                        addon.addonDefinitionId(),
                        addon.addonCodeSnapshot(),
                        addon.type(),
                        addon.labelSnapshot(),
                        addon.inputValue(),
                        addon.configurationHashSnapshot(),
                        addon.quantity(),
                        addon.pricePaise(),
                        addon.taxPaise(),
                        addon.componentVariantIdSnapshot(),
                        addon.componentUnitsPerItem(),
                        createdAt));
            }
        }
    }

    private static int resolveFiscalYear(TenantRecord tenant, Instant dbNow) {
        ZoneId zone = ZoneId.of(tenant.timezone());
        return ZonedDateTime.ofInstant(dbNow, zone).getYear();
    }

    private static Map<String, Object> buildSafeOrderMetadata(Order order) {
        return Map.of(
                "orderId", order.id().toString(),
                "displayNumber", order.displayNumber().value(),
                "ownershipType", order.ownershipType().name(),
                "paymentMethod", order.paymentMethod().name(),
                "status", order.status().name(),
                "grandTotalPaise", order.grandTotalPaise(),
                "currency", order.currency(),
                "stockReservationGroupId",
                        order.stockReservationGroupId() == null
                                ? ""
                                : order.stockReservationGroupId().toString(),
                "reservationExpiresAt",
                        order.reservationExpiresAt() == null
                                ? ""
                                : order.reservationExpiresAt().toString());
    }
}
