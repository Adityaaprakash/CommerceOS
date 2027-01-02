package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogAddonDtos.ComponentRequirement;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.checkout.application.CheckoutOrderDtos.OrderPlacementExecution;
import com.commerceos.checkout.application.CheckoutOrderDtos.OrderPlacementResponse;
import com.commerceos.checkout.application.CheckoutOrderDtos.PlaceOrderRequest;
import com.commerceos.checkout.application.CheckoutQuoteValidator.ValidateCheckoutQuoteCommand;
import com.commerceos.checkout.application.CheckoutQuoteValidator.ValidatedCheckoutQuote;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.ShippingCalculation;
import com.commerceos.checkout.application.CouponReservationPort.CouponReservationResult;
import com.commerceos.checkout.application.CouponReservationPort.RedeemCouponCommand;
import com.commerceos.checkout.application.CouponReservationPort.ReserveCouponCommand;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingDiscountInput;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.CartInputPolicy;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentMethod;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.config.GuestOrderCookieHelper;
import com.commerceos.checkout.internal.persistence.CartJdbcRepository;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.AddressSnapshotData;
import com.commerceos.customers.application.CustomerReadFacade.ContactSnapshotData;
import com.commerceos.customers.application.CustomerReadFacade.CustomerCheckoutSummary;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.AllocateReservationCommand;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationConfiguredLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationResult;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.orders.application.OrderConfirmationPort;
import com.commerceos.orders.application.OrderConfirmationPort.CodOrderConfirmationCommand;
import com.commerceos.orders.application.OrderIdempotencyPort;
import com.commerceos.orders.application.OrderIdempotencyPort.IdempotencyBeginOutcome;
import com.commerceos.orders.application.OrderPlacementPort;
import com.commerceos.orders.application.OrderPlacementPort.CreateOrderCommand;
import com.commerceos.orders.application.OrderPlacementPort.CreatedOrderDraft;
import com.commerceos.orders.application.OrderPlacementPort.FinalizeOrderCommand;
import com.commerceos.orders.application.OrderPlacementPort.OrderAddonSnapshotInput;
import com.commerceos.orders.application.OrderPlacementPort.OrderLineSnapshotInput;
import com.commerceos.orders.application.OrderPlacementPort.OrderRateLimitConfig;
import com.commerceos.orders.application.OrderReadService;
import com.commerceos.orders.application.OrderReadService.OrderDetailProjection;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderOwnershipType;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.payments.application.CodCollectionPort;
import com.commerceos.payments.application.CodCollectionPort.CodCollectionView;
import com.commerceos.payments.application.CodCollectionPort.CreateDueCodCollectionCommand;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.MDC;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Atomic Phase 6A checkout order placement orchestrator executing quote revalidation,
 * order display numbering, coupon reservation, inventory reservation, cart conversion,
 * and durable idempotency inside a single bounded-retry {@code REPEATABLE READ} transaction.
 */
@Service
public class CheckoutOrderService {

    public static final String OPERATION_CREATE_ORDER = "checkout.create_order";
    public static final int CHECKOUT_HOLD_TTL_MINUTES = 15;
    private static final int MAX_SERIALIZATION_RETRIES = 12;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    private final TenantTransactionExecutor transactions;
    private final TenantDirectory tenantDirectory;
    private final CustomerReadFacade customerReadFacade;
    private final CheckoutQuoteValidationService quoteValidationService;
    private final CheckoutShippingCalculationService shippingCalculationService;
    private final CartJdbcRepository cartRepository;
    private final CouponReservationPort couponReservationPort;
    private final InventoryReservationPort inventoryReservationPort;
    private final OrderPlacementPort orderPlacementPort;
    private final OrderConfirmationPort orderConfirmationPort;
    private final CodCollectionPort codCollectionPort;
    private final OrderIdempotencyPort orderIdempotencyPort;
    private final OrderReadService orderReadService;
    private final CheckoutCursorCodec cursorCodec;
    private final ObjectMapper objectMapper;
    private final PublicRateLimiter publicRateLimiter;
    private final GuestCartCookieHelper guestCartCookieHelper;
    private final GuestOrderCookieHelper guestOrderCookieHelper;
    private final UsageQuotaPort usageQuotaPort;

    public CheckoutOrderService(
            TenantTransactionExecutor transactions,
            TenantDirectory tenantDirectory,
            CustomerReadFacade customerReadFacade,
            CheckoutQuoteValidationService quoteValidationService,
            CheckoutShippingCalculationService shippingCalculationService,
            CartJdbcRepository cartRepository,
            CouponReservationPort couponReservationPort,
            InventoryReservationPort inventoryReservationPort,
            OrderPlacementPort orderPlacementPort,
            OrderConfirmationPort orderConfirmationPort,
            CodCollectionPort codCollectionPort,
            OrderIdempotencyPort orderIdempotencyPort,
            OrderReadService orderReadService,
            CheckoutCursorCodec cursorCodec,
            ObjectMapper objectMapper,
            PublicRateLimiter publicRateLimiter,
            GuestCartCookieHelper guestCartCookieHelper,
            GuestOrderCookieHelper guestOrderCookieHelper,
            UsageQuotaPort usageQuotaPort) {
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.quoteValidationService =
                Objects.requireNonNull(quoteValidationService, "quoteValidationService must not be null");
        this.shippingCalculationService =
                Objects.requireNonNull(shippingCalculationService, "shippingCalculationService must not be null");
        this.cartRepository = Objects.requireNonNull(cartRepository, "cartRepository must not be null");
        this.couponReservationPort =
                Objects.requireNonNull(couponReservationPort, "couponReservationPort must not be null");
        this.inventoryReservationPort =
                Objects.requireNonNull(inventoryReservationPort, "inventoryReservationPort must not be null");
        this.orderPlacementPort = Objects.requireNonNull(orderPlacementPort, "orderPlacementPort must not be null");
        this.orderConfirmationPort =
                Objects.requireNonNull(orderConfirmationPort, "orderConfirmationPort must not be null");
        this.codCollectionPort = Objects.requireNonNull(codCollectionPort, "codCollectionPort must not be null");
        this.orderIdempotencyPort =
                Objects.requireNonNull(orderIdempotencyPort, "orderIdempotencyPort must not be null");
        this.orderReadService = Objects.requireNonNull(orderReadService, "orderReadService must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.publicRateLimiter = Objects.requireNonNull(publicRateLimiter, "publicRateLimiter must not be null");
        this.guestCartCookieHelper =
                Objects.requireNonNull(guestCartCookieHelper, "guestCartCookieHelper must not be null");
        this.guestOrderCookieHelper =
                Objects.requireNonNull(guestOrderCookieHelper, "guestOrderCookieHelper must not be null");
        this.usageQuotaPort = Objects.requireNonNull(usageQuotaPort, "usageQuotaPort must not be null");
    }

    public OrderPlacementResponse placeOrderHttp(
            AuthenticatedActor actor,
            UUID tenantId,
            PlaceOrderRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse,
            String rawIdempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        OrderRateLimitConfig rateLimit = orderPlacementPort.orderRateLimitConfig();
        publicRateLimiter.checkTenantIpLimit(
                "checkout-order",
                tenantId,
                httpRequest,
                rateLimit.maxRequestsPerIp(),
                rateLimit.window(),
                rateLimit.outagePolicy());
        String rawGuestCartToken = actor == null
                ? guestCartCookieHelper.readRawGuestToken(httpRequest).orElse(null)
                : null;
        OrderPlacementExecution execution;
        try {
            execution = placeOrder(actor, tenantId, rawGuestCartToken, rawIdempotencyKey, request);
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                guestCartCookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }
        if (execution.rawGuestOrderToken() != null) {
            guestOrderCookieHelper.appendTokenAndWriteCookie(
                    httpRequest,
                    httpResponse,
                    execution.rawGuestOrderToken(),
                    orderPlacementPort.guestOrderAccessTtl());
        }
        if (execution.clearGuestCartCookie()) {
            guestCartCookieHelper.clearGuestCookie(httpResponse);
        }
        return execution.response();
    }

    public OrderPlacementResponse getStorefrontOrderStatus(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, HttpServletRequest httpRequest) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        UUID shopperId = validateShopperActor(actor, tenantId);
        List<String> guestTokens = shopperId == null ? guestOrderCookieHelper.readTokens(httpRequest) : List.of();
        if (shopperId == null && guestTokens.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED,
                    "Storefront shopper session or guest order access cookie is required.");
        }
        return transactions.executeInTenantReadOnlyTransaction(tenantId, () -> {
            TenantRecord tenant = tenantDirectory
                    .findTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            assertTenantEligibleForCheckout(tenant);
            Order order = orderReadService
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            Instant dbNow = orderReadService.dbClockNow(tenantId);
            if (shopperId != null) {
                CustomerCheckoutSummary customer = customerReadFacade
                        .findActiveCustomerForShopper(tenantId, shopperId)
                        .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
                if (!customer.customerId().equals(order.customerId())) {
                    throw CommerceOsException.notFound("Order was not found.");
                }
            } else {
                boolean validToken = guestTokens.stream()
                        .anyMatch(token -> orderPlacementPort.verifyGuestOrderToken(tenantId, order, token, dbNow));
                if (!validToken) {
                    throw CommerceOsException.notFound("Order was not found.");
                }
            }
            OrderDetailProjection detail = orderReadService.getOrderDetail(tenantId, orderId);
            CodCollectionStatus codStatus = resolveCodCollectionStatus(tenantId, detail.order());
            return OrderPlacementResponse.fromProjection(detail, false, shopperId == null, codStatus);
        });
    }

    public OrderPlacementExecution placeOrder(
            AuthenticatedActor actor,
            UUID tenantId,
            String rawGuestCartToken,
            String rawIdempotencyKey,
            PlaceOrderRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        UUID shopperId = validateShopperActor(actor, tenantId);
        if ((shopperId != null) == (rawGuestCartToken != null)) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED,
                    "Specify either an authenticated shopper session or a guest cart cookie.");
        }
        if (shopperId == null && !CartInputPolicy.isPlausibleGuestToken(rawGuestCartToken)) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Guest cart token is invalid or expired.");
        }

        String idempotencyKey = validateIdempotencyKey(rawIdempotencyKey);
        String keyHash = sha256Hex(idempotencyKey);
        String guestCartTokenHash = shopperId == null ? cursorCodec.hmacHex("guest-cart:" + rawGuestCartToken) : null;
        String emailHint = normalizeEmailInput(request.contactEmail());
        String phoneHint = normalizePhoneInput(request.contactPhone());

        for (int attempt = 1; attempt <= MAX_SERIALIZATION_RETRIES; attempt++) {
            try {
                return transactions.executeInTenantWriteRepeatableReadTransaction(
                        tenantId,
                        () -> executePlacementTransaction(
                                tenantId,
                                shopperId,
                                rawGuestCartToken,
                                guestCartTokenHash,
                                keyHash,
                                request.quoteId(),
                                request.paymentMethod(),
                                emailHint,
                                phoneHint));
            } catch (ConcurrencyFailureException ex) {
                if (attempt >= MAX_SERIALIZATION_RETRIES) {
                    throw CommerceOsException.conflict("Checkout experienced sustained concurrency; retry shortly.");
                }
                sleepSerializationBackoff(attempt);
            }
        }
        throw CommerceOsException.conflict("Checkout experienced sustained concurrency; retry shortly.");
    }

    private OrderPlacementExecution executePlacementTransaction(
            UUID tenantId,
            UUID shopperId,
            String rawGuestCartToken,
            String guestCartTokenHash,
            String keyHash,
            UUID quoteId,
            PaymentMethod requestedPaymentMethod,
            String emailHint,
            String phoneHint) {
        TenantRecord tenant = tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Storefront tenant was not found."));
        assertTenantEligibleForCheckout(tenant);

        CustomerCheckoutSummary customer = resolveCustomerLocked(tenantId, shopperId);
        String actorScope = customer != null ? "customer:" + customer.customerId() : "guest:" + guestCartTokenHash;
        String requestHash = sha256Hex("v1|" + OPERATION_CREATE_ORDER + "|" + tenantId + "|" + actorScope + "|"
                + quoteId + "|" + (requestedPaymentMethod == null ? "" : requestedPaymentMethod.name()) + "|"
                + (emailHint == null ? "" : emailHint) + "|" + (phoneHint == null ? "" : phoneHint));

        orderIdempotencyPort.acquireOperationLock(tenantId, actorScope, OPERATION_CREATE_ORDER, keyHash);
        Instant dbNow = orderReadService.dbClockNow(tenantId);
        IdempotencyBeginOutcome idempOutcome = orderIdempotencyPort.beginOrReplay(
                tenantId,
                actorScope,
                OPERATION_CREATE_ORDER,
                keyHash,
                requestHash,
                dbNow,
                orderPlacementPort.idempotencyTtl());

        if (idempOutcome.replayed()) {
            return buildReplayResult(tenantId, idempOutcome.existingResourceId(), customer, keyHash);
        }
        return placeFreshOrder(
                tenantId,
                shopperId,
                rawGuestCartToken,
                guestCartTokenHash,
                keyHash,
                quoteId,
                requestedPaymentMethod,
                emailHint,
                phoneHint,
                customer,
                actorScope,
                dbNow,
                idempOutcome.recordId());
    }

    private OrderPlacementExecution placeFreshOrder(
            UUID tenantId,
            UUID shopperId,
            String rawGuestCartToken,
            String guestCartTokenHash,
            String keyHash,
            UUID quoteId,
            PaymentMethod requestedPaymentMethod,
            String emailHint,
            String phoneHint,
            CustomerCheckoutSummary customer,
            String actorScope,
            Instant dbNow,
            UUID idempotencyRecordId) {
        // Reserve monthly commercial order quota (Level 3) prior to locking checkout quotes / carts / orders (Level 4).
        // Rolled back atomically if validation or placement fails; never billed on idempotency replays or test orders.
        usageQuotaPort.reserveUnits(tenantId, QuotaResource.MONTHLY_ORDERS, 1L);
        ValidatedCheckoutQuote validated = quoteValidationService.validateWithinActiveTransactionForOrder(
                new ValidateCheckoutQuoteCommand(tenantId, quoteId, shopperId, rawGuestCartToken));
        if (orderReadService.findByQuoteId(tenantId, quoteId).isPresent()) {
            throw CommerceOsException.conflict("Checkout quote has already been consumed by an existing order.");
        }
        CheckoutQuoteSnapshot quotedSnapshot = validated.snapshot();
        QuotePaymentMethod quotedMethod = quotedSnapshot.payment().paymentMethod();
        if (requestedPaymentMethod != null && !requestedPaymentMethod.name().equals(quotedMethod.name())) {
            throw CommerceOsException.of(
                    ApiErrorCode.QUOTE_CHANGED,
                    "Requested payment method does not match the checkout quote.",
                    List.of(new FieldViolation(
                            "/paymentMethod",
                            "Payment method does not match the checkout quote.",
                            "PAYMENT_METHOD_MISMATCH")));
        }

        PaymentMethod authoritativeMethod =
                quotedMethod == QuotePaymentMethod.COD ? PaymentMethod.COD : PaymentMethod.PREPAID;
        ShippingCalculation freshCalc =
                recalculateAuthoritatively(tenantId, shopperId, rawGuestCartToken, quotedSnapshot, authoritativeMethod);
        CheckoutQuoteSnapshot freshSnapshot = CheckoutQuoteSnapshotFactory.fromCalculation(
                quoteId,
                quotedSnapshot.keyId(),
                freshCalc,
                guestCartTokenHash,
                quotedSnapshot.lifecycle().createdAt(),
                quotedSnapshot.lifecycle().expiresAt());
        CheckoutQuoteDeltaPolicy.assertUnchanged(quotedSnapshot, freshSnapshot);

        UUID orderId = UUID.randomUUID();
        ContactSnapshotData contact = buildValidatedContact(customer, freshSnapshot, emailHint, phoneHint);
        String rawGuestOrderToken =
                customer == null ? orderPlacementPort.deriveGuestOrderToken(tenantId, orderId, keyHash) : null;
        String guestAccessHash = rawGuestOrderToken == null
                ? null
                : orderPlacementPort.hashGuestOrderToken(tenantId, orderId, rawGuestOrderToken);
        Instant guestAccessExpiresAt =
                rawGuestOrderToken == null ? null : dbNow.plus(orderPlacementPort.guestOrderAccessTtl());

        ActorType actorType = ActorType.SHOPPER;
        String actorId = customer != null ? customer.customerId().toString() : actorScope;
        String correlationId = MDC.get("correlationId");

        CreateOrderCommand createCmd = buildCreateOrderCommand(
                orderId,
                tenantId,
                customer,
                validated,
                freshCalc,
                freshSnapshot,
                contact,
                guestAccessHash,
                guestAccessExpiresAt,
                actorId,
                actorType,
                correlationId);

        CodCollectionStatus codStatus = null;
        Instant cartConvertedAt;
        if (quotedMethod == QuotePaymentMethod.PREPAID) {
            cartConvertedAt = placePrepaidOrder(
                    tenantId,
                    orderId,
                    customer,
                    freshCalc,
                    freshSnapshot,
                    createCmd,
                    actorType,
                    actorId,
                    correlationId);
        } else {
            Order confirmed = placeCodOrder(
                    tenantId,
                    orderId,
                    customer,
                    freshCalc,
                    freshSnapshot,
                    createCmd,
                    actorType,
                    actorId,
                    correlationId);
            CodCollectionView codCollection = codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                    tenantId,
                    orderId,
                    confirmed.grandTotalPaise(),
                    confirmed.currency(),
                    actorType,
                    actorId,
                    correlationId));
            codStatus = codCollection.status();
            cartConvertedAt = confirmed.updatedAt();
        }

        cartRepository.markConverted(tenantId, validated.cartId(), cartConvertedAt);
        orderIdempotencyPort.markCompleted(tenantId, idempotencyRecordId, orderId, cartConvertedAt);

        OrderDetailProjection detail = orderReadService.getOrderDetail(tenantId, orderId);
        OrderPlacementResponse response =
                OrderPlacementResponse.fromProjection(detail, false, rawGuestOrderToken != null, codStatus);
        return new OrderPlacementExecution(response, rawGuestOrderToken, customer == null);
    }

    private Instant placePrepaidOrder(
            UUID tenantId,
            UUID orderId,
            CustomerCheckoutSummary customer,
            ShippingCalculation freshCalc,
            CheckoutQuoteSnapshot freshSnapshot,
            CreateOrderCommand createCmd,
            ActorType actorType,
            String actorId,
            String correlationId) {
        CreatedOrderDraft draft = orderPlacementPort.createPendingPrepaidOrder(createCmd);
        CouponReservationResult couponReservation =
                reserveCouponIfPresent(tenantId, orderId, customer, freshSnapshot, freshCalc, actorType, actorId);
        ReservationResult stockReservation =
                reserveStock(tenantId, orderId, freshCalc, draft, ActorType.SYSTEM, "checkout:" + orderId);
        orderPlacementPort.finalizeOrderPlacement(new FinalizeOrderCommand(
                tenantId,
                orderId,
                stockReservation.reservationId(),
                stockReservation.expiresAt(),
                couponReservation != null ? couponReservation.reservationId() : null,
                actorId,
                actorType,
                correlationId));
        return draft.dbNow();
    }

    private Order placeCodOrder(
            UUID tenantId,
            UUID orderId,
            CustomerCheckoutSummary customer,
            ShippingCalculation freshCalc,
            CheckoutQuoteSnapshot freshSnapshot,
            CreateOrderCommand createCmd,
            ActorType actorType,
            String actorId,
            String correlationId) {
        CreatedOrderDraft draft = orderPlacementPort.createPendingCodOrderDraft(createCmd);
        CouponReservationResult couponReservation =
                reserveCouponIfPresent(tenantId, orderId, customer, freshSnapshot, freshCalc, actorType, actorId);
        ReservationResult stockReservation =
                reserveStock(tenantId, orderId, freshCalc, draft, ActorType.SYSTEM, "checkout:" + orderId);
        inventoryReservationPort.allocate(new AllocateReservationCommand(
                tenantId,
                stockReservation.reservationId(),
                "order:" + orderId + ":stock:allocate",
                orderId,
                ActorType.SYSTEM,
                "checkout:" + orderId,
                "COD atomic order confirmation allocation"));
        if (couponReservation != null) {
            couponReservationPort.redeem(new RedeemCouponCommand(
                    tenantId,
                    couponReservation.reservationId(),
                    orderId,
                    ActorType.SYSTEM,
                    "checkout:" + orderId,
                    "COD atomic order confirmation coupon redemption"));
        }
        return orderConfirmationPort.confirmCodOrder(new CodOrderConfirmationCommand(
                tenantId,
                orderId,
                stockReservation.reservationId(),
                stockReservation.expiresAt(),
                couponReservation != null ? couponReservation.reservationId() : null,
                actorType,
                actorId,
                correlationId));
    }

    private OrderPlacementExecution buildReplayResult(
            UUID tenantId, UUID orderId, CustomerCheckoutSummary customer, String keyHash) {
        if (orderId == null) {
            throw CommerceOsException.conflict("Checkout idempotency record is incomplete.");
        }
        OrderDetailProjection detail = orderReadService.getOrderDetail(tenantId, orderId);
        Order order = detail.order();
        if (customer != null && !customer.customerId().equals(order.customerId())) {
            throw CommerceOsException.notFound("Order was not found.");
        }
        if (customer == null && order.ownershipType() != OrderOwnershipType.GUEST) {
            throw CommerceOsException.notFound("Order was not found.");
        }
        String rawGuestToken =
                customer == null ? orderPlacementPort.deriveGuestOrderToken(tenantId, orderId, keyHash) : null;
        CodCollectionStatus codStatus = resolveCodCollectionStatus(tenantId, order);
        OrderPlacementResponse response =
                OrderPlacementResponse.fromProjection(detail, true, rawGuestToken != null, codStatus);
        return new OrderPlacementExecution(response, rawGuestToken, customer == null);
    }

    private CodCollectionStatus resolveCodCollectionStatus(UUID tenantId, Order order) {
        if (order.paymentMethod() != OrderPaymentMethod.COD) {
            return null;
        }
        return codCollectionPort
                .findByOrderId(tenantId, order.id())
                .map(CodCollectionView::status)
                .orElse(null);
    }

    private ShippingCalculation recalculateAuthoritatively(
            UUID tenantId,
            UUID shopperId,
            String rawGuestCartToken,
            CheckoutQuoteSnapshot quotedSnapshot,
            PaymentMethod authoritativeMethod) {
        try {
            var addr = quotedSnapshot.deliveryAddress();
            AddressSnapshotData addressData = shopperId == null
                    ? new AddressSnapshotData(
                            null,
                            null,
                            null,
                            addr.recipientName(),
                            addr.phone(),
                            addr.line1(),
                            addr.line2(),
                            addr.city(),
                            addr.stateCode(),
                            addr.postalCode(),
                            addr.country())
                    : null;
            return shippingCalculationService.calculate(
                    tenantId,
                    shopperId,
                    rawGuestCartToken,
                    quotedSnapshot.identity().cartVersion(),
                    addr.addressId(),
                    addressData,
                    authoritativeMethod);
        } catch (CommerceOsException ex) {
            if (ex.errorCode() == ApiErrorCode.QUOTE_CHANGED || ex.errorCode() == ApiErrorCode.QUOTE_EXPIRED) {
                throw ex;
            }
            if (ex.errorCode() == ApiErrorCode.CONFLICT || ex.errorCode() == ApiErrorCode.NOT_FOUND) {
                String pointer = authoritativeMethod == PaymentMethod.COD ? "/paymentMethod" : "/quote";
                String vCode =
                        authoritativeMethod == PaymentMethod.COD ? "COD_NOT_ELIGIBLE" : "QUOTE_REVALIDATION_FAILED";
                throw CommerceOsException.of(
                        ApiErrorCode.QUOTE_CHANGED,
                        ex.safeDetail(),
                        List.of(new FieldViolation(pointer, ex.safeDetail(), vCode)));
            }
            throw ex;
        }
    }

    private CouponReservationResult reserveCouponIfPresent(
            UUID tenantId,
            UUID orderId,
            CustomerCheckoutSummary customer,
            CheckoutQuoteSnapshot freshSnapshot,
            ShippingCalculation freshCalc,
            ActorType actorType,
            String actorId) {
        if (freshSnapshot.coupon() == null) {
            return null;
        }
        List<PricingLineCommand> pricingLines = freshCalc.context().cart().lines().stream()
                .map(line -> new PricingLineCommand(
                        line.itemId().toString(),
                        line.productId(),
                        line.variantId(),
                        line.quantity(),
                        line.selectionInputs()))
                .toList();
        PricingCommand pricingCmd = new PricingCommand(
                tenantId,
                PricingCalculationMode.CHECKOUT,
                pricingLines,
                freshCalc.context().cart().customerId(),
                null,
                freshCalc.context().destination().stateCode(),
                PricingDiscountInput.none(),
                null);
        return couponReservationPort.reserve(new ReserveCouponCommand(
                tenantId,
                "order:" + orderId + ":coupon",
                freshSnapshot.coupon().normalizedCode(),
                customer != null ? customer.customerId() : null,
                orderId,
                CHECKOUT_HOLD_TTL_MINUTES,
                pricingCmd,
                actorType,
                actorId,
                "Order placement coupon hold for " + orderId));
    }

    private ReservationResult reserveStock(
            UUID tenantId,
            UUID orderId,
            ShippingCalculation freshCalc,
            CreatedOrderDraft draft,
            ActorType actorType,
            String actorId) {
        Map<String, UUID> orderItemIdByCartLineId = new LinkedHashMap<>();
        for (var item : draft.items()) {
            orderItemIdByCartLineId.put(item.cartLineId(), item.id());
        }
        UUID originId = freshCalc.context().origin().id();
        List<ReservationConfiguredLineInput> configuredLines = new ArrayList<>();
        for (var cartLine : freshCalc.context().cart().lines()) {
            UUID orderItemId = Objects.requireNonNull(
                    orderItemIdByCartLineId.get(cartLine.itemId().toString()),
                    "Missing created order item for cartLineId " + cartLine.itemId());
            List<AddonSelectionInput> selections = cartLine.selectionInputs();
            configuredLines.add(new ReservationConfiguredLineInput(
                    cartLine.productId(),
                    cartLine.variantId(),
                    originId,
                    cartLine.quantity(),
                    selections,
                    true,
                    orderItemId));
        }
        return inventoryReservationPort.reserve(new ReserveStockCommand(
                tenantId,
                "order:" + orderId + ":stock",
                orderId,
                originId,
                CHECKOUT_HOLD_TTL_MINUTES,
                actorType,
                actorId,
                "Order placement stock hold for " + orderId,
                List.of(),
                configuredLines));
    }

    private CreateOrderCommand buildCreateOrderCommand(
            UUID orderId,
            UUID tenantId,
            CustomerCheckoutSummary customer,
            ValidatedCheckoutQuote validated,
            ShippingCalculation freshCalc,
            CheckoutQuoteSnapshot snapshot,
            ContactSnapshotData contact,
            String guestAccessHash,
            Instant guestAccessExpiresAt,
            String actorId,
            ActorType actorType,
            String correlationId) {
        Map<String, List<ComponentRequirement>> reqsByLineId = new LinkedHashMap<>();
        for (var line : freshCalc.context().cart().lines()) {
            reqsByLineId.put(line.itemId().toString(), line.componentRequirements());
        }
        List<OrderLineSnapshotInput> lineInputs = snapshot.lines().stream()
                .map(line -> toOrderLineInput(line, reqsByLineId.getOrDefault(line.lineId(), List.of())))
                .toList();

        return new CreateOrderCommand(
                orderId,
                tenantId,
                customer != null ? customer.customerId() : null,
                validated.quoteId(),
                validated.cartId(),
                snapshot.coupon() != null ? snapshot.coupon().couponId() : null,
                false,
                guestAccessHash,
                guestAccessExpiresAt,
                serializeContactSnapshot(contact, customer != null),
                serializeAddressSnapshot(snapshot),
                serializePolicySnapshot(snapshot),
                snapshot.totals().configuredMerchandiseSubtotalPaise(),
                snapshot.totals().totalMerchandiseDiscountPaise(),
                snapshot.shipping().shippingBeforeDiscountPaise(),
                snapshot.shipping().shippingDiscountPaise(),
                snapshot.payment().codFeePaise(),
                snapshot.totals().aggregateTaxablePaise(),
                snapshot.totals().cgstPaise(),
                snapshot.totals().sgstPaise(),
                snapshot.totals().utgstPaise(),
                snapshot.totals().igstPaise(),
                snapshot.totals().totalGstPaise(),
                snapshot.totals().grandTotalPaise(),
                lineInputs,
                actorId,
                actorType,
                correlationId);
    }

    private OrderLineSnapshotInput toOrderLineInput(QuoteLineSnapshot line, List<ComponentRequirement> componentReqs) {
        List<OrderAddonSnapshotInput> addons = line.addons().stream()
                .map(addon -> {
                    int unitsPerItem = resolveUnitsPerItem(addon.type(), addon.componentVariantId(), componentReqs);
                    return new OrderAddonSnapshotInput(
                            addon.addonId(),
                            addon.code(),
                            OrderAddonType.valueOf(addon.type().name()),
                            addon.label(),
                            addon.normalizedValue(),
                            line.configurationHash(),
                            addon.type() == AddonType.OPTION_COMPONENT
                                    ? line.quantity() * Math.max(1, unitsPerItem)
                                    : line.quantity(),
                            addon.unitPricePaise(),
                            0L,
                            addon.componentVariantId(),
                            unitsPerItem);
                })
                .toList();
        return new OrderLineSnapshotInput(
                line.productId(),
                line.variantId(),
                line.lineId(),
                line.productSlug(),
                line.sku(),
                line.productTitle(),
                line.optionSignature() == null ? "" : line.optionSignature(),
                serializeJson(Map.of(
                        "optionSignature",
                        line.optionSignature() == null ? "" : line.optionSignature(),
                        "addons",
                        line.addons())),
                line.hsnCode(),
                line.taxClass().name(),
                line.appliedTaxRule() != null ? line.appliedTaxRule().ruleId() : null,
                line.appliedTaxRule() != null ? line.appliedTaxRule().version() : null,
                line.taxBreakdown().gstRateBps(),
                line.codAllowed(),
                line.quantity(),
                line.baseUnitPricePaise(),
                line.addonUnitTotalPaise(),
                line.configuredUnitPricePaise(),
                Math.multiplyExact(line.addonUnitTotalPaise(), (long) line.quantity()),
                line.extendedLineAmountPaise(),
                line.totalDiscountPaise(),
                line.taxableAmountPaise(),
                line.taxBreakdown().cgstPaise(),
                line.taxBreakdown().sgstPaise(),
                line.taxBreakdown().utgstPaise(),
                line.taxBreakdown().igstPaise(),
                0L,
                line.finalLinePayablePaise(),
                addons);
    }

    private static int resolveUnitsPerItem(
            AddonType type, UUID componentVariantId, List<ComponentRequirement> requirements) {
        if (type != AddonType.OPTION_COMPONENT) {
            return 0;
        }
        return requirements.stream()
                .filter(req -> componentVariantId != null && componentVariantId.equals(req.componentVariantId()))
                .mapToInt(ComponentRequirement::quantity)
                .findFirst()
                .orElse(1);
    }

    private ContactSnapshotData buildValidatedContact(
            CustomerCheckoutSummary customer, CheckoutQuoteSnapshot snapshot, String emailHint, String phoneHint) {
        String effectiveEmail = emailHint != null ? emailHint : (customer != null ? customer.normalizedEmail() : null);
        String fallbackName = snapshot.deliveryAddress().recipientName();
        String fallbackPhone =
                phoneHint != null ? phoneHint : snapshot.deliveryAddress().phone();
        return customerReadFacade.validateOrderContact(effectiveEmail, phoneHint, fallbackName, fallbackPhone);
    }

    private CustomerCheckoutSummary resolveCustomerLocked(UUID tenantId, UUID shopperId) {
        if (shopperId == null) {
            return null;
        }
        if (!customerReadFacade.isActiveShopper(tenantId, shopperId)) {
            throw CommerceOsException.notFound("Checkout quote was not found.");
        }
        return customerReadFacade
                .findActiveCustomerLockedForShareByShopperId(tenantId, shopperId)
                .orElseThrow(() -> CommerceOsException.notFound("Checkout quote was not found."));
    }

    private static UUID validateShopperActor(AuthenticatedActor actor, UUID tenantId) {
        if (actor == null) {
            return null;
        }
        if (actor.audience() != AuthAudience.SHOPPER) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Only shopper or storefront guest sessions may access checkout.");
        }
        if (actor.authState() != AuthSessionState.AUTHENTICATED
                || actor.userId() == null
                || !tenantId.equals(actor.tenantId())) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Valid shopper session required.");
        }
        return actor.userId();
    }

    private static void assertTenantEligibleForCheckout(TenantRecord tenant) {
        if (!tenant.storefrontPublished()
                || tenant.status() == TenantStatus.ARCHIVED
                || tenant.status() == TenantStatus.SUSPENDED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant is not active or published.");
        }
        if (tenant.status() == TenantStatus.RESTRICTED) {
            throw CommerceOsException.forbidden("New checkouts are blocked while tenant workspace is RESTRICTED.");
        }
    }

    private static String validateIdempotencyKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header is required.",
                    List.of(new FieldViolation("/Idempotency-Key", "Idempotency-Key is required.", "REQUIRED")));
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH || trimmed.chars().anyMatch(ch -> ch < 0x21 || ch > 0x7E)) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header format is invalid.",
                    List.of(new FieldViolation(
                            "/Idempotency-Key",
                            "Idempotency-Key must be 1..128 printable ASCII characters without spaces.",
                            "INVALID_FORMAT")));
        }
        return trimmed;
    }

    private static String normalizeEmailInput(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim().toLowerCase();
    }

    private static String normalizePhoneInput(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private String serializeContactSnapshot(ContactSnapshotData contact, boolean accountOrder) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("recipientName", contact.recipientName());
        map.put("email", contact.normalizedEmail());
        map.put("phone", contact.phone());
        map.put("ownershipType", accountOrder ? "ACCOUNT" : "GUEST");
        return serializeJson(map);
    }

    private String serializeAddressSnapshot(CheckoutQuoteSnapshot snapshot) {
        Map<String, Object> map = new LinkedHashMap<>();
        var addr = snapshot.deliveryAddress();
        map.put("addressId", addr.addressId());
        map.put("addressVersion", addr.addressVersion());
        map.put("recipientName", addr.recipientName());
        map.put("phone", addr.phone());
        map.put("line1", addr.line1());
        map.put("line2", addr.line2());
        map.put("city", addr.city());
        map.put("stateCode", addr.stateCode());
        map.put("postalCode", addr.postalCode());
        map.put("country", addr.country());
        return serializeJson(map);
    }

    private String serializePolicySnapshot(CheckoutQuoteSnapshot snapshot) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("snapshotFormatVersion", snapshot.snapshotFormatVersion());
        map.put("originLocationId", snapshot.stockOrigin().locationId());
        map.put("originVersion", snapshot.stockOrigin().version());
        map.put("originStateCode", snapshot.stockOrigin().stateCode());
        map.put("shippingZoneId", snapshot.shipping().shippingZoneId());
        map.put("shippingZoneVersion", snapshot.shipping().shippingZoneVersion());
        map.put("shippingMethod", snapshot.shipping().method().name());
        map.put("shippingTaxRuleId", snapshot.shipping().configuredShippingTaxRuleId());
        map.put(
                "shippingTaxRuleVersion",
                snapshot.shipping().appliedShippingTaxRule() != null
                        ? snapshot.shipping().appliedShippingTaxRule().version()
                        : null);
        map.put("codTaxRuleId", snapshot.payment().configuredCodTaxRuleId());
        map.put(
                "codTaxRuleVersion",
                snapshot.payment().appliedCodTaxRule() != null
                        ? snapshot.payment().appliedCodTaxRule().version()
                        : null);
        map.put("taxPolicyVersion", snapshot.taxContext().taxPolicyVersion());
        map.put("supplyType", snapshot.taxContext().supplyType().name());
        map.put("stateComponentType", snapshot.taxContext().stateComponentType().name());
        map.put("taxInclusivePricing", snapshot.taxContext().taxInclusivePricing());
        map.put(
                "gstRegistrationType",
                snapshot.taxContext().gstRegistrationType().name());
        if (snapshot.coupon() != null) {
            map.put("couponId", snapshot.coupon().couponId());
            map.put("couponVersion", snapshot.coupon().couponVersion());
            map.put("couponCode", snapshot.coupon().normalizedCode());
        }
        return serializeJson(map);
    }

    private String serializeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed serializing order snapshot JSON", ex);
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void sleepSerializationBackoff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(12, 35) * Math.min(attempt, 4L));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw CommerceOsException.conflict("Checkout request interrupted during concurrency retry.");
        }
    }
}
