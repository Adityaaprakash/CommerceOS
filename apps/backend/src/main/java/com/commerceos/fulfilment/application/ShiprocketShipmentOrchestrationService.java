package com.commerceos.fulfilment.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.VariantLogistics;
import com.commerceos.fulfilment.application.FulfilmentDtos.AssignShiprocketAwbRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.CreateShiprocketShipmentRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentResponse;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShiprocketServiceabilityResponse;
import com.commerceos.fulfilment.application.ShippingProviderPort.AssignAwbRequest;
import com.commerceos.fulfilment.application.ShippingProviderPort.AwbAssignmentResult;
import com.commerceos.fulfilment.application.ShippingProviderPort.CourierOption;
import com.commerceos.fulfilment.application.ShippingProviderPort.CreateExternalShipmentRequest;
import com.commerceos.fulfilment.application.ShippingProviderPort.ExternalOrderLookupOutcome;
import com.commerceos.fulfilment.application.ShippingProviderPort.ExternalShipmentResult;
import com.commerceos.fulfilment.application.ShippingProviderPort.PickupScheduleResult;
import com.commerceos.fulfilment.application.ShippingProviderPort.SchedulePickupRequest;
import com.commerceos.fulfilment.application.ShippingProviderPort.ServiceabilityQuery;
import com.commerceos.fulfilment.application.ShippingProviderPort.ShippingConnectionContext;
import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentItem;
import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingCredentialsPayload;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingOperationState;
import com.commerceos.fulfilment.domain.ShippingOperationType;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.domain.ShippingProviderOperation;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingConnectionJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingProviderOperationJdbcRepository;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.StockLocationSummary;
import com.commerceos.orders.application.OrderFulfilmentPort;
import com.commerceos.orders.application.OrderFulfilmentPort.InvoiceSummary;
import com.commerceos.orders.application.OrderFulfilmentPort.OrderFulfilmentContext;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * Coordinates external Shiprocket courier operations ({@code serviceability}, {@code create},
 * {@code assign-awb}, {@code schedule-pickup}) using a two-transaction leased pattern that never
 * holds PostgreSQL locks across external HTTP I/O and reconciles creation timeouts by channel order ID.
 */
@Service
public class ShiprocketShipmentOrchestrationService {

    private final MerchantAuthorizationGuard authGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ShipmentJdbcRepository shipmentRepository;
    private final ShippingConnectionJdbcRepository connectionRepository;
    private final ShippingProviderOperationJdbcRepository operationRepository;
    private final OrderFulfilmentPort orderFulfilmentPort;
    private final InventoryReadFacade inventoryReadFacade;
    private final CatalogReadFacade catalogReadFacade;
    private final ShippingEnvelopeCryptoService cryptoService;
    private final ShippingProperties properties;
    private final AuditRecorder auditRecorder;
    private final List<ShippingProviderPort> providerPorts;
    private final JsonMapper jsonMapper;

    public ShiprocketShipmentOrchestrationService(
            MerchantAuthorizationGuard authGuard,
            TenantTransactionExecutor tenantTxExecutor,
            ShipmentJdbcRepository shipmentRepository,
            ShippingConnectionJdbcRepository connectionRepository,
            ShippingProviderOperationJdbcRepository operationRepository,
            OrderFulfilmentPort orderFulfilmentPort,
            InventoryReadFacade inventoryReadFacade,
            CatalogReadFacade catalogReadFacade,
            ShippingEnvelopeCryptoService cryptoService,
            ShippingProperties properties,
            AuditRecorder auditRecorder,
            List<ShippingProviderPort> providerPorts,
            JsonMapper jsonMapper) {
        this.authGuard = Objects.requireNonNull(authGuard);
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor);
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository);
        this.connectionRepository = Objects.requireNonNull(connectionRepository);
        this.operationRepository = Objects.requireNonNull(operationRepository);
        this.orderFulfilmentPort = Objects.requireNonNull(orderFulfilmentPort);
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade);
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade);
        this.cryptoService = Objects.requireNonNull(cryptoService);
        this.properties = Objects.requireNonNull(properties);
        this.auditRecorder = Objects.requireNonNull(auditRecorder);
        this.providerPorts = providerPorts == null ? List.of() : List.copyOf(providerPorts);
        this.jsonMapper = Objects.requireNonNull(jsonMapper);
    }

    public ShiprocketServiceabilityResponse checkServiceability(
            AuthenticatedActor actor, UUID tenantId, UUID shipmentId, ShippingMode requestedMode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFILMENT_VIEW);

        record ServiceabilityPlan(
                ShippingConnectionContext connCtx,
                String pickupPin,
                String deliveryPin,
                BigDecimal weightKg,
                boolean cod) {}

        ServiceabilityPlan plan = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Shipment shipment = loadShipment(tenantId, shipmentId);
            OrderFulfilmentContext orderCtx =
                    orderFulfilmentPort.readOrderAndItemsForFulfilment(tenantId, shipment.orderId());
            Order order = orderCtx.order();
            ShippingMode mode = resolveEffectiveMode(order, requestedMode);
            ShippingConnection conn = loadActiveConnection(tenantId, mode);
            StockLocationSummary origin = inventoryReadFacade
                    .findActiveStockLocation(tenantId)
                    .orElseThrow(() -> CommerceOsException.conflict("Active merchant stock origin is not configured."));
            String deliveryPin = ShippingParcelCalculator.extractPostalCode(jsonMapper, shipment.addressSnapshotJson());
            if (deliveryPin == null || deliveryPin.isBlank()) {
                throw CommerceOsException.conflict("Shipment delivery postalCode is missing.");
            }
            List<ShipmentItem> items = shipmentRepository.findItemsByShipmentId(tenantId, shipmentId);
            Map<UUID, OrderItem> itemMap = ShippingParcelCalculator.mapOrderItems(orderCtx.items());
            Map<UUID, VariantLogistics> logistics = loadVariantLogistics(tenantId, itemMap);
            BigDecimal weightKg = ShippingParcelCalculator.computeTotalWeightKg(items, itemMap, logistics);
            return new ServiceabilityPlan(
                    buildConnectionContext(conn),
                    origin.postalCode(),
                    deliveryPin,
                    weightKg,
                    order.paymentMethod() == OrderPaymentMethod.COD);
        });

        assertOutsideTransaction();
        List<CourierOption> couriers = resolveShiprocketPort()
                .checkServiceability(
                        plan.connCtx(),
                        new ServiceabilityQuery(plan.pickupPin(), plan.deliveryPin(), plan.weightKg(), plan.cod()));
        return new ShiprocketServiceabilityResponse(
                shipmentId, plan.pickupPin(), plan.deliveryPin(), plan.weightKg(), plan.cod(), couriers);
    }

    public ShipmentResponse createExternalShipment(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID shipmentId,
            String rawIdempotencyKey,
            CreateShiprocketShipmentRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String leaseOwner = "node:" + UUID.randomUUID();
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        CreatePlan plan = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);
            Shipment snapshot = loadShipment(tenantId, shipmentId);
            OrderFulfilmentContext orderCtx =
                    orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, snapshot.orderId());
            Shipment locked = lockShipment(tenantId, shipmentId);
            assertMutablePreDispatchShipment(locked);
            ShippingMode mode = resolveEffectiveMode(orderCtx.order(), request != null ? request.mode() : null);

            if (locked.providerShipmentId() != null) {
                return new CreatePlan.AlreadyDone(buildShipmentResponse(tenantId, locked, true));
            }
            ShippingConnection conn = loadActiveConnection(tenantId, mode);
            List<ShipmentItem> shipItems = shipmentRepository.findItemsByShipmentId(tenantId, shipmentId);
            Map<UUID, OrderItem> itemMap = ShippingParcelCalculator.mapOrderItems(orderCtx.items());
            Map<UUID, VariantLogistics> logistics = loadVariantLogistics(tenantId, itemMap);
            CreateExternalShipmentRequest externalReq = ShippingParcelCalculator.buildExternalRequest(
                    jsonMapper,
                    orderCtx.order(),
                    locked,
                    conn.pickupLocationName(),
                    shipItems,
                    itemMap,
                    logistics,
                    request);
            String reqHash = sha256Hex("sr:create|" + shipmentId + "|" + externalReq.localChannelOrderId());

            ShippingProviderOperation op = acquireOrRecoverLease(
                    tenantId,
                    locked.id(),
                    conn,
                    ShippingOperationType.CREATE_ORDER,
                    reqHash,
                    leaseOwner,
                    orderCtx.dbNow());
            return op.reconcileAttempts() > 0 || op.leaseGeneration() > 1L
                    ? new CreatePlan.Reconcile(op, buildConnectionContext(conn), externalReq.localChannelOrderId())
                    : new CreatePlan.Execute(op, buildConnectionContext(conn), externalReq);
        });

        assertOutsideTransaction();
        if (plan instanceof CreatePlan.AlreadyDone done) {
            return done.response();
        }
        if (plan instanceof CreatePlan.Reconcile rec) {
            return executeCreateReconciliation(tenantId, actorId, correlationId, rec);
        }
        CreatePlan.Execute exec = (CreatePlan.Execute) plan;
        return executeExternalCreate(tenantId, actorId, correlationId, exec);
    }

    public ShipmentResponse assignAwb(
            AuthenticatedActor actor, UUID tenantId, UUID shipmentId, AssignShiprocketAwbRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String leaseOwner = "node:" + UUID.randomUUID();
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        AwbPlan plan = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);
            Shipment snapshot = loadShipment(tenantId, shipmentId);
            OrderFulfilmentContext orderCtx =
                    orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, snapshot.orderId());
            Shipment locked = lockShipment(tenantId, shipmentId);
            assertMutablePreDispatchShipment(locked);
            if (locked.providerShipmentId() == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "External Shiprocket shipment must be created before AWB assignment.");
            }
            if (locked.trackingNumber() != null && !locked.trackingNumber().isBlank()) {
                return new AwbPlan.AlreadyDone(buildShipmentResponse(tenantId, locked, true));
            }
            ShippingConnection conn = loadBoundConnection(tenantId, locked);
            Long courierId = request != null ? request.courierCompanyId() : null;
            String reqHash = sha256Hex("sr:awb|" + shipmentId + "|" + locked.providerShipmentId() + "|" + courierId);
            ShippingProviderOperation op = acquireOrRecoverLease(
                    tenantId,
                    locked.id(),
                    conn,
                    ShippingOperationType.ASSIGN_AWB,
                    reqHash,
                    leaseOwner,
                    orderCtx.dbNow());
            return new AwbPlan.Execute(op, buildConnectionContext(conn), locked.providerShipmentId(), courierId);
        });

        assertOutsideTransaction();
        if (plan instanceof AwbPlan.AlreadyDone done) {
            return done.response();
        }
        AwbPlan.Execute exec = (AwbPlan.Execute) plan;
        return executeAwbAssignment(tenantId, actorId, correlationId, exec);
    }

    public ShipmentResponse schedulePickup(AuthenticatedActor actor, UUID tenantId, UUID shipmentId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String leaseOwner = "node:" + UUID.randomUUID();
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        PickupPlan plan = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);
            Shipment snapshot = loadShipment(tenantId, shipmentId);
            OrderFulfilmentContext orderCtx =
                    orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, snapshot.orderId());
            Shipment locked = lockShipment(tenantId, shipmentId);
            assertMutablePreDispatchShipment(locked);
            if (locked.providerShipmentId() == null
                    || locked.trackingNumber() == null
                    || locked.trackingNumber().isBlank()) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Shiprocket AWB must be assigned before scheduling pickup.");
            }
            if (locked.pickupTokenNumber() != null || locked.pickupScheduledAt() != null) {
                return new PickupPlan.AlreadyDone(buildShipmentResponse(tenantId, locked, true));
            }
            ShippingConnection conn = loadBoundConnection(tenantId, locked);
            String reqHash = sha256Hex("sr:pickup|" + shipmentId + "|" + locked.providerShipmentId());
            ShippingProviderOperation op = acquireOrRecoverLease(
                    tenantId,
                    locked.id(),
                    conn,
                    ShippingOperationType.SCHEDULE_PICKUP,
                    reqHash,
                    leaseOwner,
                    orderCtx.dbNow());
            return new PickupPlan.Execute(op, buildConnectionContext(conn), locked.providerShipmentId());
        });

        assertOutsideTransaction();
        if (plan instanceof PickupPlan.AlreadyDone done) {
            return done.response();
        }
        PickupPlan.Execute exec = (PickupPlan.Execute) plan;
        return executePickupScheduling(tenantId, actorId, correlationId, exec);
    }

    private ShipmentResponse executeExternalCreate(
            UUID tenantId, String actorId, String correlationId, CreatePlan.Execute exec) {
        ShippingProviderPort port = resolveShiprocketPort();
        ExternalShipmentResult res = port.createExternalShipment(exec.connCtx(), exec.request());
        if (res.providerShipmentId() != null && res.providerOrderId() != null) {
            return persistCreateSuccess(
                    tenantId,
                    exec.op(),
                    exec.connCtx().connectionId(),
                    res.providerOrderId(),
                    res.providerShipmentId(),
                    res.rawStatus(),
                    ShippingOperationState.SUCCEEDED,
                    actorId,
                    correlationId);
        }
        if (res.ambiguousTimeout()) {
            ExternalOrderLookupOutcome lookup = port.findExternalOrderByChannelOrderId(
                    exec.connCtx(), exec.request().localChannelOrderId());
            if (lookup instanceof ExternalOrderLookupOutcome.Found found) {
                return persistCreateSuccess(
                        tenantId,
                        exec.op(),
                        exec.connCtx().connectionId(),
                        found.order().providerOrderId(),
                        found.order().providerShipmentId(),
                        found.order().rawStatus(),
                        ShippingOperationState.RECONCILED,
                        actorId,
                        correlationId);
            }
            markOperationAmbiguous(tenantId, exec.op(), res.safeErrorCode(), res.safeSummary(), actorId, correlationId);
            throw CommerceOsException.of(
                    ApiErrorCode.SHIPPING_OUTCOME_UNRESOLVED,
                    "Shiprocket shipment creation timed out and remains ambiguous pending reconciliation.");
        }
        markOperationFailed(tenantId, exec.op(), res.safeErrorCode(), res.safeSummary());
        throw CommerceOsException.of(
                ApiErrorCode.SHIPPING_CONFIGURATION_INVALID,
                res.safeSummary() != null ? res.safeSummary() : "Shiprocket rejected shipment creation.");
    }

    private ShipmentResponse executeCreateReconciliation(
            UUID tenantId, String actorId, String correlationId, CreatePlan.Reconcile rec) {
        ExternalOrderLookupOutcome lookup =
                resolveShiprocketPort().findExternalOrderByChannelOrderId(rec.connCtx(), rec.channelOrderId());
        if (lookup instanceof ExternalOrderLookupOutcome.Found found) {
            return persistCreateSuccess(
                    tenantId,
                    rec.op(),
                    rec.connCtx().connectionId(),
                    found.order().providerOrderId(),
                    found.order().providerShipmentId(),
                    found.order().rawStatus(),
                    ShippingOperationState.RECONCILED,
                    actorId,
                    correlationId);
        }
        if (lookup instanceof ExternalOrderLookupOutcome.NotFound) {
            markOperationFailed(tenantId, rec.op(), "RECONCILED_NOT_CREATED", "Confirmed absent on Shiprocket.");
            throw CommerceOsException.conflict(
                    "Confirmed prior ambiguous creation did not create a Shiprocket shipment; retry safely.");
        }
        ExternalOrderLookupOutcome.Unavailable unavail = (ExternalOrderLookupOutcome.Unavailable) lookup;
        markOperationAmbiguous(
                tenantId, rec.op(), unavail.safeErrorCode(), unavail.safeSummary(), actorId, correlationId);
        throw CommerceOsException.of(
                ApiErrorCode.SHIPPING_OUTCOME_UNRESOLVED, "Unable to confirm Shiprocket creation status right now.");
    }

    private ShipmentResponse executeAwbAssignment(
            UUID tenantId, String actorId, String correlationId, AwbPlan.Execute exec) {
        AwbAssignmentResult res = resolveShiprocketPort()
                .assignAwb(exec.connCtx(), new AssignAwbRequest(exec.providerShipmentId(), exec.courierCompanyId()));
        if (res.awbCode() != null && !res.awbCode().isBlank()) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                Instant dbNow = connectionRepository.dbClockNow(tenantId);
                Shipment locked = lockShipment(tenantId, exec.op().shipmentId());
                int opUpdated = operationRepository.completeWithFence(
                        tenantId,
                        exec.op().id(),
                        exec.op().leaseGeneration(),
                        ShippingOperationState.SUCCEEDED,
                        locked.providerOrderId(),
                        locked.providerShipmentId(),
                        res.awbCode(),
                        exec.op().reconcileAttempts(),
                        null,
                        null,
                        dbNow);
                if (opUpdated != 1) {
                    throw CommerceOsException.conflict("Shipping AWB lease lost fence; reload shipment.");
                }
                String trackingUrl = ShippingParcelCalculator.buildTrackingUrl(res.awbCode());
                if (shipmentRepository.recordProviderAwbAssigned(
                                tenantId,
                                locked.id(),
                                locked.version(),
                                res.courierName(),
                                res.awbCode(),
                                trackingUrl,
                                res.courierCompanyId(),
                                res.rawStatus(),
                                dbNow)
                        != 1) {
                    throw CommerceOsException.conflict("Concurrent shipment modification during AWB assignment.");
                }
                Shipment refreshed = loadShipment(tenantId, locked.id());
                recordAudit(
                        tenantId,
                        actorId,
                        "SHIPROCKET_AWB_ASSIGNED",
                        locked.id(),
                        Map.of("awbCode", res.awbCode(), "courier", safeText(res.courierName())),
                        dbNow,
                        correlationId);
                return buildShipmentResponse(tenantId, refreshed, false);
            });
        }
        if (res.ambiguousTimeout()) {
            markOperationAmbiguous(tenantId, exec.op(), res.safeErrorCode(), res.safeSummary(), actorId, correlationId);
            throw CommerceOsException.of(
                    ApiErrorCode.SHIPPING_OUTCOME_UNRESOLVED, "Shiprocket AWB assignment timed out cleanly.");
        }
        markOperationFailed(tenantId, exec.op(), res.safeErrorCode(), res.safeSummary());
        throw CommerceOsException.of(
                ApiErrorCode.SHIPPING_CONFIGURATION_INVALID,
                res.safeSummary() != null ? res.safeSummary() : "Shiprocket rejected AWB assignment.");
    }

    private ShipmentResponse executePickupScheduling(
            UUID tenantId, String actorId, String correlationId, PickupPlan.Execute exec) {
        PickupScheduleResult res = resolveShiprocketPort()
                .schedulePickup(exec.connCtx(), new SchedulePickupRequest(exec.providerShipmentId()));
        if (res.scheduled()) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                Instant dbNow = connectionRepository.dbClockNow(tenantId);
                Shipment locked = lockShipment(tenantId, exec.op().shipmentId());
                int opUpdated = operationRepository.completeWithFence(
                        tenantId,
                        exec.op().id(),
                        exec.op().leaseGeneration(),
                        ShippingOperationState.SUCCEEDED,
                        locked.providerOrderId(),
                        locked.providerShipmentId(),
                        locked.trackingNumber(),
                        exec.op().reconcileAttempts(),
                        null,
                        null,
                        dbNow);
                if (opUpdated != 1) {
                    throw CommerceOsException.conflict("Pickup lease lost fence; reload shipment.");
                }
                Instant scheduledAt = res.scheduledDate() != null ? res.scheduledDate() : dbNow;
                if (shipmentRepository.recordProviderPickupScheduled(
                                tenantId,
                                locked.id(),
                                locked.version(),
                                res.pickupTokenNumber(),
                                scheduledAt,
                                res.rawStatus(),
                                dbNow)
                        != 1) {
                    throw CommerceOsException.conflict("Concurrent shipment modification during pickup scheduling.");
                }
                Shipment refreshed = loadShipment(tenantId, locked.id());
                recordAudit(
                        tenantId,
                        actorId,
                        "SHIPROCKET_PICKUP_SCHEDULED",
                        locked.id(),
                        Map.of("pickupToken", safeText(res.pickupTokenNumber())),
                        dbNow,
                        correlationId);
                return buildShipmentResponse(tenantId, refreshed, false);
            });
        }
        if (res.ambiguousTimeout()) {
            markOperationAmbiguous(tenantId, exec.op(), res.safeErrorCode(), res.safeSummary(), actorId, correlationId);
            throw CommerceOsException.of(
                    ApiErrorCode.SHIPPING_OUTCOME_UNRESOLVED, "Shiprocket pickup scheduling timed out.");
        }
        markOperationFailed(tenantId, exec.op(), res.safeErrorCode(), res.safeSummary());
        throw CommerceOsException.of(
                ApiErrorCode.SHIPPING_CONFIGURATION_INVALID,
                res.safeSummary() != null ? res.safeSummary() : "Shiprocket rejected pickup scheduling.");
    }

    private ShipmentResponse persistCreateSuccess(
            UUID tenantId,
            ShippingProviderOperation op,
            UUID connectionId,
            String providerOrderId,
            String providerShipmentId,
            String rawStatus,
            ShippingOperationState finalOpState,
            String actorId,
            String correlationId) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            Shipment locked = lockShipment(tenantId, op.shipmentId());
            if (locked.providerShipmentId() != null) {
                return buildShipmentResponse(tenantId, locked, true);
            }
            int opUpdated = operationRepository.completeWithFence(
                    tenantId,
                    op.id(),
                    op.leaseGeneration(),
                    finalOpState,
                    providerOrderId,
                    providerShipmentId,
                    null,
                    op.reconcileAttempts(),
                    null,
                    null,
                    dbNow);
            if (opUpdated != 1) {
                throw CommerceOsException.conflict("Shipping operation lease fence expired; reload shipment.");
            }
            if (shipmentRepository.recordProviderShipmentCreated(
                            tenantId,
                            locked.id(),
                            locked.version(),
                            connectionId,
                            ShippingProvider.SHIPROCKET,
                            providerOrderId,
                            providerShipmentId,
                            rawStatus,
                            dbNow)
                    != 1) {
                throw CommerceOsException.conflict("Concurrent shipment modification during provider registration.");
            }
            Shipment refreshed = loadShipment(tenantId, locked.id());
            recordAudit(
                    tenantId,
                    actorId,
                    "SHIPROCKET_ORDER_CREATED",
                    locked.id(),
                    Map.of("providerOrderId", providerOrderId, "providerShipmentId", providerShipmentId),
                    dbNow,
                    correlationId);
            return buildShipmentResponse(tenantId, refreshed, false);
        });
    }

    private ShippingProviderOperation acquireOrRecoverLease(
            UUID tenantId,
            UUID shipmentId,
            ShippingConnection conn,
            ShippingOperationType type,
            String reqHash,
            String leaseOwner,
            Instant dbNow) {
        Optional<ShippingProviderOperation> existingOpt =
                operationRepository.findActiveOrAmbiguous(tenantId, shipmentId, type);
        Instant leaseUntil = dbNow.plus(properties.shiprocket().operationLeaseDuration());
        if (existingOpt.isPresent()) {
            ShippingProviderOperation cur = existingOpt.get();
            if (cur.isLeaseActive(dbNow)) {
                throw CommerceOsException.of(
                        ApiErrorCode.SHIPPING_OPERATION_IN_PROGRESS,
                        "Shiprocket operation " + type + " is already in progress for shipment " + shipmentId);
            }
            if (cur.reconcileAttempts() >= properties.shiprocket().maxReconcileAttempts()) {
                throw CommerceOsException.of(
                        ApiErrorCode.SHIPPING_OUTCOME_UNRESOLVED,
                        "Shiprocket operation exceeded reconciliation attempts and requires manual investigation.");
            }
            long nextGen = cur.leaseGeneration() + 1L;
            if (operationRepository.renewLeaseForRecovery(
                            tenantId, cur.id(), cur.version(), leaseOwner, nextGen, leaseUntil, dbNow)
                    != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.SHIPPING_OPERATION_IN_PROGRESS, "Concurrent lease recovery collision.");
            }
            return operationRepository.lockByIdForUpdate(tenantId, cur.id()).orElseThrow();
        }
        String opKey = type.name().toLowerCase() + ":"
                + shipmentId.toString().replace("-", "").substring(0, 12) + ":"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        ShippingProviderOperation fresh = new ShippingProviderOperation(
                UUID.randomUUID(),
                tenantId,
                shipmentId,
                conn.id(),
                conn.credentialVersion(),
                conn.provider(),
                conn.mode(),
                type,
                opKey,
                reqHash,
                ShippingOperationState.INITIATING,
                leaseOwner,
                1L,
                leaseUntil,
                null,
                null,
                null,
                0,
                null,
                null,
                1L,
                dbNow,
                dbNow);
        operationRepository.insert(fresh);
        return fresh;
    }

    private void markOperationFailed(UUID tenantId, ShippingProviderOperation op, String errCode, String errSummary) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant now = connectionRepository.dbClockNow(tenantId);
            operationRepository.completeWithFence(
                    tenantId,
                    op.id(),
                    op.leaseGeneration(),
                    ShippingOperationState.FAILED,
                    null,
                    null,
                    null,
                    op.reconcileAttempts(),
                    SafeMetadataSanitizer.sanitizeSummary(errCode, 64),
                    SafeMetadataSanitizer.sanitizeSummary(errSummary, 255),
                    now);
            return null;
        });
    }

    private void markOperationAmbiguous(
            UUID tenantId,
            ShippingProviderOperation op,
            String errCode,
            String errSummary,
            String actorId,
            String correlationId) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant now = connectionRepository.dbClockNow(tenantId);
            operationRepository.completeWithFence(
                    tenantId,
                    op.id(),
                    op.leaseGeneration(),
                    ShippingOperationState.TIMEOUT_AMBIGUOUS,
                    null,
                    null,
                    null,
                    op.reconcileAttempts() + 1,
                    SafeMetadataSanitizer.sanitizeSummary(errCode, 64),
                    SafeMetadataSanitizer.sanitizeSummary(errSummary, 255),
                    now);
            recordAudit(
                    tenantId,
                    actorId,
                    "SHIPROCKET_OPERATION_TIMEOUT_AMBIGUOUS",
                    op.shipmentId(),
                    Map.of("operationType", op.operationType().name(), "errorCode", safeText(errCode)),
                    now,
                    correlationId);
            return null;
        });
    }

    private ShippingConnectionContext buildConnectionContext(ShippingConnection conn) {
        ShippingCredentialsPayload creds = cryptoService.decryptCredentials(
                conn.tenantId(),
                conn.id(),
                conn.credentialVersion(),
                conn.webhookSecretVersion(),
                conn.mode(),
                conn.encryptedCredentials(),
                conn.encryptedWebhookSecret());
        return new ShippingConnectionContext(
                conn.tenantId(),
                conn.id(),
                conn.connectionRef(),
                conn.credentialVersion(),
                conn.mode(),
                conn.pickupLocationName(),
                creds);
    }

    private ShippingConnection loadActiveConnection(UUID tenantId, ShippingMode mode) {
        return connectionRepository
                .findActiveByTenantProviderAndMode(tenantId, ShippingProvider.SHIPROCKET, mode)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.SHIPPING_CONNECTION_UNAVAILABLE,
                        "No active " + mode + " Shiprocket shipping connection is configured."));
    }

    private ShippingConnection loadBoundConnection(UUID tenantId, Shipment shipment) {
        if (shipment.shippingConnectionId() == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.SHIPPING_CONNECTION_UNAVAILABLE,
                    "Shipment is not bound to an active Shiprocket connection.");
        }
        return connectionRepository
                .findById(tenantId, shipment.shippingConnectionId())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.SHIPPING_CONNECTION_UNAVAILABLE, "Bound shipping connection was not found."));
    }

    private Map<UUID, VariantLogistics> loadVariantLogistics(UUID tenantId, Map<UUID, OrderItem> itemMap) {
        List<UUID> variantIds =
                itemMap.values().stream().map(OrderItem::variantId).distinct().toList();
        return catalogReadFacade.findVariantLogisticsByIds(tenantId, variantIds);
    }

    private Shipment loadShipment(UUID tenantId, UUID shipmentId) {
        return shipmentRepository
                .findById(tenantId, shipmentId)
                .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
    }

    private Shipment lockShipment(UUID tenantId, UUID shipmentId) {
        return shipmentRepository
                .lockByIdForUpdate(tenantId, shipmentId)
                .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
    }

    private ShipmentResponse buildShipmentResponse(UUID tenantId, Shipment s, boolean replay) {
        List<ShipmentItem> items = shipmentRepository.findItemsByShipmentId(tenantId, s.id());
        InvoiceSummary inv = s.state() == ShipmentState.DRAFT || s.state() == ShipmentState.PACKED
                ? null
                : orderFulfilmentPort
                        .findInvoiceSummaryByShipmentId(tenantId, s.id())
                        .orElse(null);
        return ShippingParcelCalculator.toResponse(s, items, inv, replay);
    }

    private ShippingProviderPort resolveShiprocketPort() {
        return providerPorts.stream()
                .filter(p -> p.provider() == ShippingProvider.SHIPROCKET)
                .findFirst()
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.SHIPPING_PROVIDER_UNAVAILABLE, "Shiprocket adapter is unavailable."));
    }

    private static ShippingMode resolveEffectiveMode(Order order, ShippingMode requestedMode) {
        ShippingMode orderExpected = order.testOrder() ? ShippingMode.TEST : ShippingMode.LIVE;
        if (requestedMode != null && requestedMode != orderExpected) {
            throw CommerceOsException.conflict("Requested shipping mode conflicts with order test/live mode.");
        }
        return orderExpected;
    }

    private static void assertMutablePreDispatchShipment(Shipment s) {
        if (s.manualFallback()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Shipment has been marked for manual courier fallback.");
        }
        if (s.state() != ShipmentState.DRAFT && s.state() != ShipmentState.PACKED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Shiprocket setup requires DRAFT or PACKED shipment state (current: " + s.state() + ").");
        }
    }

    private static void assertOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "External Shiprocket HTTP I/O must execute strictly outside DB transactions.");
        }
    }

    private void recordAudit(
            UUID tenantId,
            String actorId,
            String action,
            UUID shipmentId,
            Map<String, Object> meta,
            Instant now,
            String cid) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                ActorType.MERCHANT_USER,
                null,
                action,
                "shipment:" + shipmentId,
                AuditResult.SUCCESS,
                SafeMetadataSanitizer.sanitizeMap(meta),
                now,
                cid));
    }

    private static String safeText(String val) {
        return val == null ? "" : SafeMetadataSanitizer.sanitizeSummary(val, 100);
    }

    private static String sha256Hex(String val) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(val.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private sealed interface CreatePlan {
        record AlreadyDone(ShipmentResponse response) implements CreatePlan {}

        record Execute(
                ShippingProviderOperation op, ShippingConnectionContext connCtx, CreateExternalShipmentRequest request)
                implements CreatePlan {}

        record Reconcile(ShippingProviderOperation op, ShippingConnectionContext connCtx, String channelOrderId)
                implements CreatePlan {}
    }

    private sealed interface AwbPlan {
        record AlreadyDone(ShipmentResponse response) implements AwbPlan {}

        record Execute(
                ShippingProviderOperation op,
                ShippingConnectionContext connCtx,
                String providerShipmentId,
                Long courierCompanyId)
                implements AwbPlan {}
    }

    private sealed interface PickupPlan {
        record AlreadyDone(ShipmentResponse response) implements PickupPlan {}

        record Execute(ShippingProviderOperation op, ShippingConnectionContext connCtx, String providerShipmentId)
                implements PickupPlan {}
    }
}
