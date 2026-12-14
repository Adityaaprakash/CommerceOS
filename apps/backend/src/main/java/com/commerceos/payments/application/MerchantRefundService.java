package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderCreditNoteDtos.RefundCreditNoteReconciliationResponse;
import com.commerceos.orders.application.OrderCreditNotePort;
import com.commerceos.orders.application.OrderCreditNotePort.IssuedCreditNotes;
import com.commerceos.orders.application.OrderRefundPort;
import com.commerceos.orders.application.OrderRefundPort.ItemEntitlementReservation;
import com.commerceos.orders.application.OrderRefundPort.OrderRefundContext;
import com.commerceos.orders.application.OrderRefundPort.ReserveOrderRefundCommand;
import com.commerceos.orders.domain.CancellationRequest;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.Exchange;
import com.commerceos.orders.domain.ExchangeStatus;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderRefundAmountPolicy;
import com.commerceos.orders.domain.OrderRefundAmountPolicy.OrderComponentCaps;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.domain.ReturnItem;
import com.commerceos.orders.domain.ReturnResolution;
import com.commerceos.orders.domain.ReturnResolutionObligation;
import com.commerceos.orders.domain.ReturnResolutionObligationStatus;
import com.commerceos.payments.application.MerchantRefundDtos.InitiateOrderRefundRequest;
import com.commerceos.payments.application.MerchantRefundDtos.InitiateRefundLineRequest;
import com.commerceos.payments.application.MerchantRefundDtos.MerchantRefundDetailResponse;
import com.commerceos.payments.application.MerchantRefundDtos.OrderRefundItemCapacityView;
import com.commerceos.payments.application.MerchantRefundDtos.OrderRefundSummaryResponse;
import com.commerceos.payments.application.RefundCommitmentService.RefundLineCommitment;
import com.commerceos.payments.application.RefundCommitmentService.ReserveExtendedRefundCommand;
import com.commerceos.payments.application.RefundCommitmentService.ReserveOutcome;
import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundItem;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundSourceType;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.persistence.CodCollectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundItemJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundItemJdbcRepository.CommittedItemTotals;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Authoritative merchant refund orchestrator unifying online Razorpay refunds and offline COD
 * payouts under cumulative capacity locks, per-item caps, refund/exchange mutual exclusivity,
 * idempotency, and server-side step-up MFA ({@code >= 500_000} paise / INR 5,000).
 */
@Service
public class MerchantRefundService {

    public static final long STEP_UP_THRESHOLD_PAISE = 500_000L;
    public static final String EVENT_REFUND_INITIATED = "payments.refund_initiated.v1";

    private static final Set<OrderStatus> REFUNDABLE_ORDER_STATUSES = EnumSet.of(
            OrderStatus.CONFIRMED,
            OrderStatus.PROCESSING,
            OrderStatus.COMPLETED,
            OrderStatus.CANCELLED,
            OrderStatus.RTO_RETURNED);

    private static final Set<ExchangeStatus> ACTIVE_EXCHANGE_STATUSES = EnumSet.of(
            ExchangeStatus.REQUESTED,
            ExchangeStatus.RESERVED,
            ExchangeStatus.REPLACEMENT_CREATED,
            ExchangeStatus.COMPLETED);

    private static final Set<ReturnResolutionObligationStatus> ELIGIBLE_OBLIGATION_STATUSES = EnumSet.of(
            ReturnResolutionObligationStatus.PENDING, ReturnResolutionObligationStatus.REFUND_FALLBACK_PENDING);

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final OrderRefundPort orderRefundPort;
    private final OrderCreditNotePort orderCreditNotePort;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final CodCollectionJdbcRepository codCollectionRepository;
    private final RefundRecordJdbcRepository refundRepository;
    private final RefundItemJdbcRepository refundItemRepository;
    private final RefundCommitmentService refundCommitmentService;
    private final RefundExecutionService refundExecutionService;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final ObjectMapper jsonMapper;

    public MerchantRefundService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            OrderRefundPort orderRefundPort,
            OrderCreditNotePort orderCreditNotePort,
            PaymentTransactionJdbcRepository transactionRepository,
            CodCollectionJdbcRepository codCollectionRepository,
            RefundRecordJdbcRepository refundRepository,
            RefundItemJdbcRepository refundItemRepository,
            RefundCommitmentService refundCommitmentService,
            RefundExecutionService refundExecutionService,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            ObjectMapper jsonMapper) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.orderRefundPort = Objects.requireNonNull(orderRefundPort, "orderRefundPort must not be null");
        this.orderCreditNotePort = Objects.requireNonNull(orderCreditNotePort, "orderCreditNotePort must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.codCollectionRepository =
                Objects.requireNonNull(codCollectionRepository, "codCollectionRepository must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
        this.refundItemRepository =
                Objects.requireNonNull(refundItemRepository, "refundItemRepository must not be null");
        this.refundCommitmentService =
                Objects.requireNonNull(refundCommitmentService, "refundCommitmentService must not be null");
        this.refundExecutionService =
                Objects.requireNonNull(refundExecutionService, "refundExecutionService must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public MerchantRefundDetailResponse initiateOrderRefund(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            String idempotencyKey,
            InitiateOrderRefundRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.REFUND_INITIATE);
        String normalizedKey = requireOperationKey(idempotencyKey);
        ValidatedInput input = validateBasicRequest(request);
        String requestHash = hashRequest(orderId, input);

        TxReservationResult committed = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, actor.userId(), WorkspacePermission.REFUND_INITIATE);

            // Global lock ordering: orders -> payment_transactions/cod_collections -> order_items/obligations ->
            // refunds
            OrderRefundContext ctx = orderRefundPort.lockOrderRefundContext(tenantId, orderId);
            Order order = validateOrderRefundable(ctx.order());
            RefundChannel channel = resolveAndValidateChannel(order, input.channel());
            FundingTarget funding = lockFundingTarget(tenantId, order, channel);

            RefundRecord existingByKey =
                    refundRepository.findByOperationKey(tenantId, normalizedKey).orElse(null);
            if (existingByKey != null) {
                if (existingByKey.amountPaise() >= STEP_UP_THRESHOLD_PAISE) {
                    authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.REFUND_INITIATE);
                }
                assertReplayMatches(existingByKey, orderId, funding, channel, requestHash);
                List<RefundItem> items = refundItemRepository.findByRefundId(tenantId, existingByKey.id());
                return new TxReservationResult(false, existingByKey, items, List.of());
            }
            if (input.cancellationRequestId() != null) {
                refundRepository
                        .findActiveByCancellationRequestId(tenantId, input.cancellationRequestId())
                        .ifPresent(existing -> {
                            throw CommerceOsException.of(
                                    ApiErrorCode.CONFLICT,
                                    "A financial refund obligation already exists for cancellation request "
                                            + input.cancellationRequestId() + ".");
                        });
            }

            ResolvedPlan plan = resolveRefundPlan(tenantId, ctx, input);
            if (plan.totalAmountPaise() >= STEP_UP_THRESHOLD_PAISE) {
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.REFUND_INITIATE);
            }

            ReserveOutcome outcome =
                    refundCommitmentService.commitExtendedRefundObligationInTx(new ReserveExtendedRefundCommand(
                            tenantId,
                            orderId,
                            funding.paymentTransactionId(),
                            funding.codCollectionId(),
                            input.returnRequestId(),
                            input.cancellationRequestId(),
                            order.grandTotalPaise(),
                            channel,
                            plan.sourceType(),
                            normalizedKey,
                            requestHash,
                            plan.totalAmountPaise(),
                            order.currency(),
                            input.reasonCode(),
                            input.reason(),
                            "merchant:" + actor.userId(),
                            input.offlinePayoutRef(),
                            8,
                            plan.commitments(),
                            ctx.dbNow()));

            if (outcome.created() && !plan.orderReservations().isEmpty()) {
                boolean settleNow = channel != RefundChannel.GATEWAY;
                orderRefundPort.reserveRefundOrderEffectsInTx(new ReserveOrderRefundCommand(
                        tenantId,
                        orderId,
                        outcome.refund().id(),
                        input.returnRequestId(),
                        input.cancellationRequestId(),
                        settleNow,
                        plan.orderReservations(),
                        ctx.dbNow()));
            }
            if (outcome.created()) {
                recordInitiationEvents(actor, outcome.refund(), ctx.dbNow());
            }
            List<RefundItem> savedItems = refundItemRepository.findByRefundId(
                    tenantId, outcome.refund().id());
            List<UUID> issuedCreditNoteIds =
                    issueImmediateCreditNotesInTx(actor, outcome.refund(), savedItems, ctx.dbNow());
            return new TxReservationResult(outcome.created(), outcome.refund(), savedItems, issuedCreditNoteIds);
        });
        orderCreditNotePort.ensureCreditNotePdfsReady(tenantId, committed.issuedCreditNoteIds());

        RefundRecord finalRecord = committed.refund();
        if (finalRecord.refundChannel() == RefundChannel.GATEWAY
                && finalRecord.status() == RefundStatus.REQUESTED
                && finalRecord.executionStage() == RefundExecutionStage.PENDING_CLAIM) {
            RefundRecord executed = refundExecutionService.executeSingleGatewayRefundSynchronously(
                    tenantId, finalRecord.id(), "merchant-sync:" + actor.userId());
            if (executed != null) {
                finalRecord = executed;
            }
        }
        RefundRecord reloaded = finalRecord;
        List<RefundItem> finalItems = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> refundItemRepository.findByRefundId(tenantId, reloaded.id()));
        return MerchantRefundDetailResponse.fromDomain(finalRecord, finalItems, !committed.created());
    }

    public MerchantRefundDetailResponse executePendingGatewayRefund(
            AuthenticatedActor actor, UUID tenantId, UUID refundId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(refundId, "refundId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.REFUND_INITIATE);

        RefundRecord snapshot = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, actor.userId(), WorkspacePermission.REFUND_INITIATE);
            RefundRecord current = refundRepository
                    .findById(tenantId, refundId)
                    .orElseThrow(() -> CommerceOsException.notFound("Refund record was not found."));
            if (current.amountPaise() >= STEP_UP_THRESHOLD_PAISE) {
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.REFUND_INITIATE);
            }
            if (current.refundChannel() != RefundChannel.GATEWAY) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Only GATEWAY refunds can be executed against a provider.");
            }
            return current;
        });

        RefundRecord updated = refundExecutionService.executeSingleGatewayRefundSynchronously(
                tenantId, snapshot.id(), "merchant-exec:" + actor.userId());
        RefundRecord result = updated != null ? updated : snapshot;
        List<RefundItem> items = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> refundItemRepository.findByRefundId(tenantId, result.id()));
        return MerchantRefundDetailResponse.fromDomain(result, items, false);
    }

    public OrderRefundSummaryResponse getOrderRefundSummary(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            OrderRefundContext ctx = orderRefundPort.readOrderRefundContext(tenantId, orderId);
            Order order = ctx.order();
            long fundingCeiling = resolveFundingCeiling(tenantId, order);
            long committedTotal = refundRepository.sumCommittedAmountForOrder(tenantId, orderId);
            long remaining = Math.max(0L, fundingCeiling - committedTotal);

            OrderComponentCaps caps = OrderRefundAmountPolicy.computeComponentCaps(order, ctx.items());
            Map<UUID, CommittedItemTotals> itemTotals =
                    refundItemRepository.sumCommittedByOrderItemId(tenantId, orderId);
            Map<RefundItemComponentType, Long> ancillaryTotals =
                    refundItemRepository.sumCommittedAncillaryByOrderId(tenantId, orderId);

            List<OrderRefundItemCapacityView> itemCaps = ctx.items().stream()
                    .map(oi -> buildItemCapacity(oi, itemTotals.get(oi.id())))
                    .toList();

            List<RefundRecord> records = refundRepository.findByOrderId(tenantId, orderId);
            Map<UUID, List<RefundItem>> itemsByRefund = refundItemRepository.findByOrderId(tenantId, orderId).stream()
                    .collect(Collectors.groupingBy(RefundItem::refundId));
            List<MerchantRefundDetailResponse> views = records.stream()
                    .map(r -> MerchantRefundDetailResponse.fromDomain(
                            r, itemsByRefund.getOrDefault(r.id(), List.of()), false))
                    .toList();

            return new OrderRefundSummaryResponse(
                    order.id(),
                    order.paymentMethod(),
                    order.status(),
                    order.grandTotalPaise(),
                    fundingCeiling,
                    committedTotal,
                    remaining,
                    caps.maxShippingPaise(),
                    ancillaryTotals.getOrDefault(RefundItemComponentType.SHIPPING, 0L),
                    caps.maxCodFeePaise(),
                    ancillaryTotals.getOrDefault(RefundItemComponentType.COD_FEE, 0L),
                    itemCaps,
                    views);
        });
    }

    public MerchantRefundDetailResponse getRefundDetail(AuthenticatedActor actor, UUID tenantId, UUID refundId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(refundId, "refundId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            RefundRecord record = refundRepository
                    .findById(tenantId, refundId)
                    .orElseThrow(() -> CommerceOsException.notFound("Refund record was not found."));
            List<RefundItem> items = refundItemRepository.findByRefundId(tenantId, refundId);
            return MerchantRefundDetailResponse.fromDomain(record, items, false);
        });
    }

    public RefundCreditNoteReconciliationResponse reconcileRefundCreditNotes(
            AuthenticatedActor actor, UUID tenantId, UUID refundId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(refundId, "refundId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.REFUND_INITIATE);

        record ReconcileResult(UUID orderId, long amountPaise, List<UUID> creditNoteIds, boolean idempotentReplay) {}
        ReconcileResult result = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, actor.userId(), WorkspacePermission.REFUND_INITIATE);
            RefundRecord current = refundRepository
                    .findById(tenantId, refundId)
                    .orElseThrow(() -> CommerceOsException.notFound("Refund record was not found."));
            if (current.status() != RefundStatus.SUCCEEDED
                    || current.outcomeUncertainty() != RefundOutcomeUncertainty.NONE) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Credit notes can only be issued for SUCCEEDED refunds without outcome uncertainty.");
            }
            OrderRefundContext ctx = orderRefundPort.lockOrderRefundContext(tenantId, current.orderId());
            List<RefundItem> items = refundItemRepository.findByRefundId(tenantId, refundId);
            IssuedCreditNotes issued =
                    orderCreditNotePort.issueCreditNotesForRefundInTx(RefundOutcomeProcessor.buildCreditNoteCommand(
                            current,
                            items,
                            ActorType.MERCHANT_USER,
                            "merchant:" + actor.userId(),
                            MDC.get("correlationId"),
                            ctx.dbNow()));
            return new ReconcileResult(
                    current.orderId(), current.amountPaise(), issued.creditNoteIds(), !issued.newlyCreated());
        });

        orderCreditNotePort.ensureCreditNotePdfsReady(tenantId, result.creditNoteIds());
        return orderCreditNotePort.buildRefundCreditNoteReconciliation(
                tenantId,
                result.orderId(),
                refundId,
                result.amountPaise(),
                result.idempotentReplay(),
                ActorType.MERCHANT_USER,
                "merchant:" + actor.userId());
    }

    private List<UUID> issueImmediateCreditNotesInTx(
            AuthenticatedActor actor, RefundRecord refund, List<RefundItem> savedItems, Instant dbNow) {
        if (refund.status() != RefundStatus.SUCCEEDED || refund.outcomeUncertainty() != RefundOutcomeUncertainty.NONE) {
            return List.of();
        }
        IssuedCreditNotes issued =
                orderCreditNotePort.issueCreditNotesForRefundInTx(RefundOutcomeProcessor.buildCreditNoteCommand(
                        refund,
                        savedItems,
                        ActorType.MERCHANT_USER,
                        "merchant:" + actor.userId(),
                        MDC.get("correlationId"),
                        dbNow));
        return issued.creditNoteIds();
    }

    private ResolvedPlan resolveRefundPlan(UUID tenantId, OrderRefundContext ctx, ValidatedInput input) {
        Order order = ctx.order();
        Map<UUID, OrderItem> itemsById = ctx.items().stream().collect(Collectors.toMap(OrderItem::id, i -> i));
        Map<UUID, CommittedItemTotals> priorItems =
                refundItemRepository.sumCommittedByOrderItemId(tenantId, order.id());
        Map<RefundItemComponentType, Long> priorAncillary =
                refundItemRepository.sumCommittedAncillaryByOrderId(tenantId, order.id());
        OrderComponentCaps componentCaps = OrderRefundAmountPolicy.computeComponentCaps(order, ctx.items());

        if (input.returnRequestId() != null
                && (input.lines() == null || input.lines().isEmpty())) {
            return resolveReturnDerivedPlan(ctx, input, itemsById, priorItems);
        }
        if (input.cancellationRequestId() != null
                && (input.lines() == null || input.lines().isEmpty())) {
            return resolveCancellationDerivedPlan(ctx, input, itemsById, priorItems, componentCaps, priorAncillary);
        }
        if (input.lines() != null && !input.lines().isEmpty()) {
            return resolveExplicitLinePlan(ctx, input, itemsById, priorItems, componentCaps, priorAncillary);
        }
        return resolveOrderAdjustmentPlan(ctx, input, priorItems);
    }

    private ResolvedPlan resolveReturnDerivedPlan(
            OrderRefundContext ctx,
            ValidatedInput input,
            Map<UUID, OrderItem> itemsById,
            Map<UUID, CommittedItemTotals> priorItems) {
        List<ReturnResolutionObligation> obligations = ctx.returnObligations().stream()
                .filter(ob -> ob.returnRequestId().equals(input.returnRequestId()))
                .filter(ob -> ELIGIBLE_OBLIGATION_STATUSES.contains(ob.status()))
                .toList();
        if (obligations.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Return request has no pending refund-eligible resolution obligations.");
        }
        Map<UUID, ReturnItem> returnItemsById =
                ctx.returnItems().stream().collect(Collectors.toMap(ReturnItem::id, ri -> ri));

        List<RefundLineCommitment> commitments = new ArrayList<>();
        List<ItemEntitlementReservation> reservations = new ArrayList<>();
        boolean fallbackPresent = false;
        long sum = 0L;

        for (ReturnResolutionObligation ob : obligations) {
            assertNoActiveExchange(ctx.exchanges(), ob.id());
            OrderItem oi = itemsById.get(ob.orderItemId());
            ReturnItem ri = returnItemsById.get(ob.returnItemId());
            int qty = ri != null ? ri.inspectedQty() : 0;
            if (oi == null || qty <= 0) {
                throw CommerceOsException.conflict("Return item or inspected quantity missing for obligation.");
            }
            CommittedItemTotals committed = priorItems.getOrDefault(oi.id(), new CommittedItemTotals(0, 0L));
            validateItemHeadroom(oi, committed, qty, 0L, true);
            long lineAmount = OrderRefundAmountPolicy.proRateRemainingItemAmount(
                    oi, oi.refundedQty(), committed.amountPaise(), qty);
            validateItemHeadroom(oi, committed, qty, lineAmount, true);
            if (lineAmount <= 0L) {
                throw CommerceOsException.of(
                        ApiErrorCode.REFUND_LIMIT_EXCEEDED, "No remaining monetary balance for returned order item.");
            }
            if (ob.requestedResolution() == ReturnResolution.EXCHANGE
                    || ob.status() == ReturnResolutionObligationStatus.REFUND_FALLBACK_PENDING) {
                fallbackPresent = true;
            }
            commitments.add(
                    new RefundLineCommitment(oi.id(), ri.id(), ob.id(), RefundItemComponentType.ITEM, qty, lineAmount));
            reservations.add(new ItemEntitlementReservation(oi.id(), ri.id(), ob.id(), qty, true));
            sum = Math.addExact(sum, lineAmount);
        }
        if (input.amountPaise() != null && input.amountPaise() != sum) {
            throw CommerceOsException.validationFailed(
                    "Supplied amountPaise does not match derived return obligation refund total.",
                    List.of(new FieldViolation("/amountPaise", "Expected " + sum + " paise.", "MISMATCH")));
        }
        RefundSourceType source =
                fallbackPresent ? RefundSourceType.RETURN_FALLBACK : RefundSourceType.RETURN_OBLIGATION;
        return new ResolvedPlan(source, sum, commitments, reservations);
    }

    private ResolvedPlan resolveCancellationDerivedPlan(
            OrderRefundContext ctx,
            ValidatedInput input,
            Map<UUID, OrderItem> itemsById,
            Map<UUID, CommittedItemTotals> priorItems,
            OrderComponentCaps caps,
            Map<RefundItemComponentType, Long> priorAncillary) {
        CancellationRequest req = ctx.cancellations().stream()
                .filter(c -> c.id().equals(input.cancellationRequestId()))
                .findFirst()
                .orElseThrow(() -> CommerceOsException.notFound("Cancellation request was not found."));
        if (req.status() == CancellationRequestStatus.REJECTED
                || req.status() == CancellationRequestStatus.PENDING_REVIEW) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Cancellation request is not approved for refund.");
        }
        List<CancellationLinePayload> lines = readCancellationLines(req.itemsSnapshotJson());
        List<RefundLineCommitment> commitments = new ArrayList<>();
        List<ItemEntitlementReservation> reservations = new ArrayList<>();
        long itemSum = 0L;

        for (CancellationLinePayload line : lines) {
            OrderItem oi = itemsById.get(line.orderItemId());
            if (oi == null || line.quantity() <= 0) {
                throw CommerceOsException.conflict("Cancellation line does not match order item.");
            }
            CommittedItemTotals committed = priorItems.getOrDefault(oi.id(), new CommittedItemTotals(0, 0L));
            validateItemHeadroom(oi, committed, line.quantity(), 0L, false);
            long amount = OrderRefundAmountPolicy.proRateRemainingItemAmount(
                    oi, oi.refundedQty(), committed.amountPaise(), line.quantity());
            validateItemHeadroom(oi, committed, line.quantity(), amount, false);
            if (amount > 0L) {
                commitments.add(new RefundLineCommitment(
                        oi.id(), null, null, RefundItemComponentType.ITEM, line.quantity(), amount));
                itemSum = Math.addExact(itemSum, amount);
            }
            reservations.add(new ItemEntitlementReservation(oi.id(), null, null, line.quantity(), false));
        }
        boolean fullOrderCancelled = ctx.items().stream().allMatch(i -> i.cancelledQty() == i.orderedQty());
        long total = itemSum;
        if (fullOrderCancelled) {
            total = appendRemainingCancellationAncillaries(caps, priorAncillary, commitments, total);
        }
        if (total <= 0L) {
            throw CommerceOsException.of(ApiErrorCode.REFUND_LIMIT_EXCEEDED, "No refundable cancellation balance.");
        }
        if (input.amountPaise() != null && input.amountPaise() != total) {
            throw CommerceOsException.validationFailed(
                    "Supplied amountPaise does not match derived cancellation refund total.",
                    List.of(new FieldViolation("/amountPaise", "Expected " + total + " paise.", "MISMATCH")));
        }
        return new ResolvedPlan(RefundSourceType.CANCELLATION_REQUEST, total, commitments, reservations);
    }

    private ResolvedPlan resolveExplicitLinePlan(
            OrderRefundContext ctx,
            ValidatedInput input,
            Map<UUID, OrderItem> itemsById,
            Map<UUID, CommittedItemTotals> priorItems,
            OrderComponentCaps caps,
            Map<RefundItemComponentType, Long> priorAncillary) {
        List<RefundLineCommitment> commitments = new ArrayList<>();
        List<ItemEntitlementReservation> reservations = new ArrayList<>();
        Map<UUID, ReturnResolutionObligation> obligationsById =
                ctx.returnObligations().stream().collect(Collectors.toMap(ReturnResolutionObligation::id, ob -> ob));
        Map<UUID, ReturnItem> returnItemsById =
                ctx.returnItems().stream().collect(Collectors.toMap(ReturnItem::id, ri -> ri));

        long sum = 0L;
        long addedShipping = 0L;
        long addedCodFee = 0L;
        Map<UUID, CommittedItemTotals> runningItems = new HashMap<>(priorItems);
        Set<UUID> seenObligations = new HashSet<>();
        for (InitiateRefundLineRequest reqLine : input.lines()) {
            RefundItemComponentType type = resolveLineComponentType(reqLine);
            if (type == RefundItemComponentType.ITEM) {
                long amount = appendExplicitItemLine(
                        reqLine,
                        input,
                        ctx,
                        itemsById,
                        obligationsById,
                        returnItemsById,
                        seenObligations,
                        runningItems,
                        commitments,
                        reservations);
                sum = Math.addExact(sum, amount);
            } else {
                long amount = validateAncillaryLine(
                        type, reqLine.amountPaise(), addedShipping, addedCodFee, caps, priorAncillary, ctx, priorItems);
                if (type == RefundItemComponentType.SHIPPING) {
                    addedShipping = Math.addExact(addedShipping, amount);
                } else if (type == RefundItemComponentType.COD_FEE) {
                    addedCodFee = Math.addExact(addedCodFee, amount);
                }
                commitments.add(new RefundLineCommitment(null, null, null, type, 0, amount));
                sum = Math.addExact(sum, amount);
            }
        }
        if (input.amountPaise() != null && input.amountPaise() != sum) {
            throw CommerceOsException.validationFailed(
                    "Supplied amountPaise must match sum of refund lines.",
                    List.of(new FieldViolation("/amountPaise", "Expected " + sum + " paise.", "MISMATCH")));
        }
        return new ResolvedPlan(resolveManualOrLinkedSource(input), sum, commitments, reservations);
    }

    private static long appendRemainingCancellationAncillaries(
            OrderComponentCaps caps,
            Map<RefundItemComponentType, Long> priorAncillary,
            List<RefundLineCommitment> commitments,
            long total) {
        long remShip = Math.max(
                0L, caps.maxShippingPaise() - priorAncillary.getOrDefault(RefundItemComponentType.SHIPPING, 0L));
        long remCod =
                Math.max(0L, caps.maxCodFeePaise() - priorAncillary.getOrDefault(RefundItemComponentType.COD_FEE, 0L));
        long updated = total;
        if (remShip > 0L) {
            commitments.add(new RefundLineCommitment(null, null, null, RefundItemComponentType.SHIPPING, 0, remShip));
            updated = Math.addExact(updated, remShip);
        }
        if (remCod > 0L) {
            commitments.add(new RefundLineCommitment(null, null, null, RefundItemComponentType.COD_FEE, 0, remCod));
            updated = Math.addExact(updated, remCod);
        }
        return updated;
    }

    private static RefundItemComponentType resolveLineComponentType(InitiateRefundLineRequest reqLine) {
        if (reqLine.componentType() != null) {
            return reqLine.componentType();
        }
        if (reqLine.orderItemId() != null) {
            return RefundItemComponentType.ITEM;
        }
        throw CommerceOsException.validationFailed("Refund line componentType is required.", List.of());
    }

    private static RefundSourceType resolveManualOrLinkedSource(ValidatedInput input) {
        if (input.returnRequestId() != null) {
            return RefundSourceType.RETURN_OBLIGATION;
        }
        return input.cancellationRequestId() != null
                ? RefundSourceType.CANCELLATION_REQUEST
                : RefundSourceType.MERCHANT_MANUAL;
    }

    private long appendExplicitItemLine(
            InitiateRefundLineRequest reqLine,
            ValidatedInput input,
            OrderRefundContext ctx,
            Map<UUID, OrderItem> itemsById,
            Map<UUID, ReturnResolutionObligation> obligationsById,
            Map<UUID, ReturnItem> returnItemsById,
            Set<UUID> seenObligations,
            Map<UUID, CommittedItemTotals> runningItems,
            List<RefundLineCommitment> commitments,
            List<ItemEntitlementReservation> reservations) {
        OrderItem oi = itemsById.get(reqLine.orderItemId());
        if (oi == null || reqLine.quantity() == null || reqLine.quantity() <= 0) {
            throw CommerceOsException.validationFailed(
                    "Invalid item refund line.",
                    List.of(new FieldViolation("/lines", "Valid orderItemId and quantity > 0 required.", "INVALID")));
        }
        ReturnResolutionObligation ob = resolveAndCheckObligation(
                reqLine.returnResolutionObligationId(), oi.id(), obligationsById, seenObligations, ctx);
        boolean returnOnly = input.returnRequestId() != null || ob != null;
        CommittedItemTotals committed = runningItems.getOrDefault(oi.id(), new CommittedItemTotals(0, 0L));
        validateItemHeadroom(oi, committed, reqLine.quantity(), 0L, returnOnly);
        long amount = reqLine.amountPaise() != null
                ? reqLine.amountPaise()
                : OrderRefundAmountPolicy.proRateRemainingItemAmount(
                        oi, oi.refundedQty() + committed.quantity(), committed.amountPaise(), reqLine.quantity());
        if (amount <= 0L) {
            throw CommerceOsException.of(ApiErrorCode.REFUND_LIMIT_EXCEEDED, "Refund line amount must be positive.");
        }
        validateItemHeadroom(oi, committed, reqLine.quantity(), amount, returnOnly);
        runningItems.put(
                oi.id(),
                new CommittedItemTotals(committed.quantity() + reqLine.quantity(), committed.amountPaise() + amount));
        UUID riId = ob != null && returnItemsById.containsKey(ob.returnItemId())
                ? returnItemsById.get(ob.returnItemId()).id()
                : null;
        UUID obId = ob != null ? ob.id() : null;
        commitments.add(new RefundLineCommitment(
                oi.id(), riId, obId, RefundItemComponentType.ITEM, reqLine.quantity(), amount));
        reservations.add(new ItemEntitlementReservation(oi.id(), riId, obId, reqLine.quantity(), returnOnly));
        return amount;
    }

    private static ReturnResolutionObligation resolveAndCheckObligation(
            UUID obligationId,
            UUID orderItemId,
            Map<UUID, ReturnResolutionObligation> obligationsById,
            Set<UUID> seenObligations,
            OrderRefundContext ctx) {
        if (obligationId == null) {
            return null;
        }
        if (!seenObligations.add(obligationId)) {
            throw CommerceOsException.validationFailed("Duplicate returnResolutionObligationId in request.", List.of());
        }
        ReturnResolutionObligation ob = obligationsById.get(obligationId);
        if (ob == null) {
            throw CommerceOsException.notFound("Referenced return resolution obligation was not found.");
        }
        if (!ELIGIBLE_OBLIGATION_STATUSES.contains(ob.status())
                || !ob.orderItemId().equals(orderItemId)) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Return obligation is unavailable for refund.");
        }
        assertNoActiveExchange(ctx.exchanges(), ob.id());
        return ob;
    }

    private long validateAncillaryLine(
            RefundItemComponentType type,
            Long rawAmount,
            long addedShipping,
            long addedCodFee,
            OrderComponentCaps caps,
            Map<RefundItemComponentType, Long> priorAncillary,
            OrderRefundContext ctx,
            Map<UUID, CommittedItemTotals> priorItems) {
        long amount = rawAmount == null ? 0L : rawAmount;
        if (amount <= 0L) {
            throw CommerceOsException.validationFailed("Ancillary refund line amountPaise must be > 0.", List.of());
        }
        if (type == RefundItemComponentType.SHIPPING) {
            long committedShip = priorAncillary.getOrDefault(RefundItemComponentType.SHIPPING, 0L);
            if (committedShip + addedShipping + amount > caps.maxShippingPaise()) {
                throw CommerceOsException.of(
                        ApiErrorCode.REFUND_LIMIT_EXCEEDED, "Refund exceeds remaining refundable shipping.");
            }
        } else if (type == RefundItemComponentType.COD_FEE) {
            long committedCod = priorAncillary.getOrDefault(RefundItemComponentType.COD_FEE, 0L);
            if (committedCod + addedCodFee + amount > caps.maxCodFeePaise()) {
                throw CommerceOsException.of(
                        ApiErrorCode.REFUND_LIMIT_EXCEEDED, "Refund exceeds remaining refundable COD fee.");
            }
        } else if (amount > computeAdjustmentRemainingCeiling(ctx, priorItems)) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED, "Refund adjustment exceeds non-exchanged order capacity.");
        }
        return amount;
    }

    private ResolvedPlan resolveOrderAdjustmentPlan(
            OrderRefundContext ctx, ValidatedInput input, Map<UUID, CommittedItemTotals> priorItems) {
        if (input.amountPaise() == null || input.amountPaise() <= 0L) {
            throw CommerceOsException.validationFailed(
                    "Either refund lines, returnRequestId, cancellationRequestId, or positive amountPaise is required.",
                    List.of(new FieldViolation("/amountPaise", "Positive amountPaise or lines required.", "REQUIRED")));
        }
        long ceiling = computeAdjustmentRemainingCeiling(ctx, priorItems);
        if (input.amountPaise() > ceiling) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Requested refund exceeds remaining non-exchanged order balance " + ceiling + " paise.");
        }
        return new ResolvedPlan(
                RefundSourceType.MERCHANT_MANUAL,
                input.amountPaise(),
                List.of(new RefundLineCommitment(
                        null, null, null, RefundItemComponentType.ORDER_ADJUSTMENT, 0, input.amountPaise())),
                List.of());
    }

    private long computeAdjustmentRemainingCeiling(OrderRefundContext ctx, Map<UUID, CommittedItemTotals> priorItems) {
        long exchangedValue = 0L;
        for (OrderItem oi : ctx.items()) {
            if (oi.replacementQty() > 0) {
                exchangedValue = Math.addExact(
                        exchangedValue,
                        Math.multiplyExact(oi.lineTotalPaise(), (long) oi.replacementQty()) / oi.orderedQty());
            }
        }
        long committedOrder = refundRepository.sumCommittedAmountForOrder(
                ctx.order().tenantId(), ctx.order().id());
        return Math.max(0L, ctx.order().grandTotalPaise() - exchangedValue - committedOrder);
    }

    private static void validateItemHeadroom(
            OrderItem oi, CommittedItemTotals committed, int deltaQty, long deltaAmountPaise, boolean returnOnly) {
        int eligibleUnits =
                (returnOnly ? oi.returnedQty() : (oi.returnedQty() + oi.cancelledQty())) - oi.replacementQty();
        if (oi.refundedQty() + deltaQty > eligibleUnits || committed.quantity() + deltaQty > eligibleUnits) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Requested refund quantity exceeds eligible returned/cancelled non-exchanged units for item "
                            + oi.id());
        }
        if (committed.amountPaise() + deltaAmountPaise > oi.lineTotalPaise()) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Cumulative refund for item " + oi.id() + " exceeds line total " + oi.lineTotalPaise() + " paise.");
        }
    }

    private static void assertNoActiveExchange(List<Exchange> exchanges, UUID obligationId) {
        boolean conflict = exchanges.stream()
                .anyMatch(ex -> ex.returnResolutionObligationId().equals(obligationId)
                        && ACTIVE_EXCHANGE_STATUSES.contains(ex.status()));
        if (conflict) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Return obligation is claimed by an active exchange and cannot also be refunded.");
        }
    }

    private FundingTarget lockFundingTarget(UUID tenantId, Order order, RefundChannel channel) {
        if (order.paymentMethod() == OrderPaymentMethod.PREPAID) {
            PaymentTransaction tx = transactionRepository
                    .findOrderFundingTransaction(tenantId, order.id())
                    .flatMap(found -> transactionRepository.lockByIdForUpdate(tenantId, found.id()))
                    .orElseThrow(() -> CommerceOsException.of(
                            ApiErrorCode.INVALID_TRANSITION,
                            "Order has no captured prepaid payment transaction eligible for refund."));
            return new FundingTarget(tx.id(), null);
        }
        CodCollection cod = codCollectionRepository
                .lockByOrderIdForUpdate(tenantId, order.id())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "COD order has no collection record eligible for refund."));
        if (cod.status() != CodCollectionStatus.COLLECTED && cod.status() != CodCollectionStatus.RECONCILED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Uncollected COD order (" + cod.status() + ") cannot be refunded.");
        }
        if (channel != RefundChannel.BANK_TRANSFER && channel != RefundChannel.UPI_PAYOUT) {
            throw CommerceOsException.validationFailed(
                    "COD refunds require BANK_TRANSFER or UPI_PAYOUT channel.", List.of());
        }
        return new FundingTarget(null, cod.id());
    }

    private long resolveFundingCeiling(UUID tenantId, Order order) {
        if (order.paymentMethod() == OrderPaymentMethod.PREPAID) {
            return transactionRepository
                    .findOrderFundingTransaction(tenantId, order.id())
                    .map(PaymentTransaction::amountPaise)
                    .orElse(0L);
        }
        return codCollectionRepository
                .findByOrderId(tenantId, order.id())
                .filter(c ->
                        c.status() == CodCollectionStatus.COLLECTED || c.status() == CodCollectionStatus.RECONCILED)
                .map(c -> c.collectedAmountPaise() == null ? 0L : c.collectedAmountPaise())
                .orElse(0L);
    }

    private static Order validateOrderRefundable(Order order) {
        if (order.exchangeId() != null || order.grandTotalPaise() <= 0L) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Replacement or zero-total orders cannot be refunded monetarily.");
        }
        if (!REFUNDABLE_ORDER_STATUSES.contains(order.status())) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Orders in " + order.status() + " status are not eligible for refund.");
        }
        return order;
    }

    private static RefundChannel resolveAndValidateChannel(Order order, RefundChannel requested) {
        if (order.paymentMethod() == OrderPaymentMethod.PREPAID) {
            if (requested != null && requested != RefundChannel.GATEWAY) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Prepaid orders must use GATEWAY refund channel rather than offline channels.");
            }
            return RefundChannel.GATEWAY;
        }
        if (requested == null || requested == RefundChannel.GATEWAY) {
            throw CommerceOsException.validationFailed(
                    "Offline refund channel BANK_TRANSFER or UPI_PAYOUT is required for COD orders.",
                    List.of(new FieldViolation(
                            "/refundChannel", "Use BANK_TRANSFER or UPI_PAYOUT for COD refunds.", "INVALID_CHANNEL")));
        }
        return requested;
    }

    private static void assertReplayMatches(
            RefundRecord existing, UUID orderId, FundingTarget funding, RefundChannel channel, String requestHash) {
        boolean sameOrder = existing.orderId().equals(orderId);
        boolean sameChannel = existing.refundChannel() == channel;
        boolean sameTx = Objects.equals(existing.paymentTransactionId(), funding.paymentTransactionId());
        boolean sameCod = Objects.equals(existing.codCollectionId(), funding.codCollectionId());
        boolean sameHash =
                existing.requestHash() != null && existing.requestHash().equals(requestHash);
        if (!sameOrder || !sameChannel || !sameTx || !sameCod || !sameHash) {
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT,
                    "Idempotency-Key was already used with a different refund payload or order.");
        }
    }

    private OrderRefundItemCapacityView buildItemCapacity(OrderItem oi, CommittedItemTotals totals) {
        CommittedItemTotals t = totals != null ? totals : new CommittedItemTotals(0, 0L);
        int eligibleUnits = Math.max(0, oi.returnedQty() + oi.cancelledQty() - oi.replacementQty());
        int remQty = Math.max(0, eligibleUnits - oi.refundedQty());
        long remPaise = Math.max(0L, oi.lineTotalPaise() - t.amountPaise());
        return new OrderRefundItemCapacityView(
                oi.id(),
                oi.skuSnapshot(),
                oi.titleSnapshot(),
                oi.orderedQty(),
                oi.cancelledQty(),
                oi.returnedQty(),
                oi.replacementQty(),
                oi.refundedQty(),
                remQty,
                oi.lineTotalPaise(),
                t.amountPaise(),
                remPaise);
    }

    private void recordInitiationEvents(AuthenticatedActor actor, RefundRecord refund, Instant now) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("refundId", refund.id().toString());
        meta.put("orderId", refund.orderId().toString());
        meta.put("refundChannel", refund.refundChannel().name());
        meta.put("refundSourceType", refund.refundSourceType().name());
        meta.put("amountPaise", refund.amountPaise());
        meta.put("status", refund.status().name());
        auditRecorder.recordTenant(new TenantAuditEntry(
                refund.tenantId(),
                actor.userId().toString(),
                ActorType.MERCHANT_USER,
                null,
                "PAYMENT_REFUND_INITIATED",
                "refund:" + refund.id(),
                AuditResult.SUCCESS,
                meta,
                now,
                refund.orderId().toString()));
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                refund.tenantId(),
                UUID.randomUUID(),
                "Refund",
                refund.id().toString(),
                refund.version(),
                EVENT_REFUND_INITIATED,
                1,
                meta,
                now,
                null));
    }

    private List<CancellationLinePayload> readCancellationLines(String json) {
        try {
            return jsonMapper.readValue(
                    json,
                    jsonMapper.getTypeFactory().constructCollectionType(List.class, CancellationLinePayload.class));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Corrupt cancellation items snapshot", ex);
        }
    }

    private static ValidatedInput validateBasicRequest(InitiateOrderRefundRequest request) {
        if (request == null) {
            throw CommerceOsException.validationFailed("Refund request body is required.", List.of());
        }
        String reasonCode = SafeMetadataSanitizer.sanitizeSummary(request.reasonCode(), 64);
        String reason = SafeMetadataSanitizer.sanitizeSummary(request.reason(), 255);
        List<FieldViolation> violations = new ArrayList<>();
        if (reasonCode == null || reasonCode.isBlank()) {
            violations.add(new FieldViolation("/reasonCode", "reasonCode is required.", "REQUIRED"));
        }
        if (reason == null || reason.isBlank()) {
            violations.add(new FieldViolation("/reason", "reason is required.", "REQUIRED"));
        }
        if (request.returnRequestId() != null && request.cancellationRequestId() != null) {
            violations.add(new FieldViolation(
                    "/returnRequestId", "Cannot combine returnRequestId and cancellationRequestId.", "CONFLICT"));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid refund request.", violations);
        }
        String payoutRef = SafeMetadataSanitizer.sanitizeSummary(request.offlinePayoutRef(), 128);
        return new ValidatedInput(
                request.returnRequestId(),
                request.cancellationRequestId(),
                request.refundChannel(),
                request.lines() == null ? List.of() : request.lines(),
                request.amountPaise(),
                payoutRef != null && payoutRef.isBlank() ? null : payoutRef,
                reasonCode,
                reason);
    }

    private static String requireOperationKey(String raw) {
        if (raw == null || raw.isBlank() || raw.trim().length() > 128) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header is required.",
                    List.of(new FieldViolation(
                            "/headers/Idempotency-Key", "Idempotency-Key must be 1..128 characters.", "REQUIRED")));
        }
        return raw.trim();
    }

    private static String hashRequest(UUID orderId, ValidatedInput input) {
        String linesKey = input.lines().stream()
                .sorted(Comparator.comparing((InitiateRefundLineRequest l) -> l.componentType() == null
                                ? "ITEM"
                                : l.componentType().name())
                        .thenComparing(l -> String.valueOf(l.orderItemId()))
                        .thenComparing(l -> String.valueOf(l.returnResolutionObligationId())))
                .map(l ->
                        (l.componentType() == null ? "ITEM" : l.componentType().name())
                                + ":" + l.orderItemId()
                                + ":" + l.returnResolutionObligationId()
                                + ":" + l.quantity()
                                + ":" + l.amountPaise())
                .collect(Collectors.joining(","));
        String raw = orderId
                + "|" + input.returnRequestId()
                + "|" + input.cancellationRequestId()
                + "|" + input.channel()
                + "|" + input.amountPaise()
                + "|" + input.offlinePayoutRef()
                + "|" + input.reasonCode()
                + "|" + input.reason()
                + "|" + linesKey;
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record ValidatedInput(
            UUID returnRequestId,
            UUID cancellationRequestId,
            RefundChannel channel,
            List<InitiateRefundLineRequest> lines,
            Long amountPaise,
            String offlinePayoutRef,
            String reasonCode,
            String reason) {}

    private record FundingTarget(UUID paymentTransactionId, UUID codCollectionId) {}

    private record TxReservationResult(
            boolean created, RefundRecord refund, List<RefundItem> items, List<UUID> issuedCreditNoteIds) {}

    private record ResolvedPlan(
            RefundSourceType sourceType,
            long totalAmountPaise,
            List<RefundLineCommitment> commitments,
            List<ItemEntitlementReservation> orderReservations) {}

    private record CancellationLinePayload(UUID orderItemId, int quantity) {}
}
