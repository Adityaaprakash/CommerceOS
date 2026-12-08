package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderIdempotencyPort;
import com.commerceos.orders.application.OrderIdempotencyPort.IdempotencyBeginOutcome;
import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.orders.application.OrderPaymentAccessPort.PayableOrderContext;
import com.commerceos.orders.domain.Order;
import com.commerceos.payments.application.PaymentDtos.PaymentAttemptResponse;
import com.commerceos.payments.application.PaymentProviderPort.CreateOrderOutcome;
import com.commerceos.payments.application.PaymentProviderPort.CreateProviderOrderCommand;
import com.commerceos.payments.application.PaymentProviderPort.FetchOrderPaymentsOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FindOrdersOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderOrderSummary;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.PaymentReceiptPolicy;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.persistence.PaymentAttemptJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Concurrency-safe, leased Razorpay payment attempt initiation and timeout-reconciliation
 * orchestrator. Keeps all external HTTP calls strictly outside database transactions.
 */
@Service
public class PaymentInitiationService {

    public static final String OPERATION_INITIATE_PAYMENT = "payments.initiate";
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    private final TenantTransactionExecutor tenantTxExecutor;
    private final TenantDirectory tenantDirectory;
    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final OrderIdempotencyPort idempotencyPort;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final PaymentAttemptJdbcRepository attemptRepository;
    private final PaymentEnvelopeCryptoService cryptoService;
    private final PaymentProviderPort providerPort;
    private final PaymentProperties properties;
    private final PublicRateLimiter rateLimiter;
    private final AuditRecorder auditRecorder;

    public PaymentInitiationService(
            TenantTransactionExecutor tenantTxExecutor,
            TenantDirectory tenantDirectory,
            OrderPaymentAccessPort orderPaymentAccessPort,
            OrderIdempotencyPort idempotencyPort,
            PaymentConnectionJdbcRepository connectionRepository,
            PaymentAttemptJdbcRepository attemptRepository,
            PaymentEnvelopeCryptoService cryptoService,
            PaymentProviderPort providerPort,
            PaymentProperties properties,
            PublicRateLimiter rateLimiter,
            AuditRecorder auditRecorder) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.idempotencyPort = Objects.requireNonNull(idempotencyPort, "idempotencyPort must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.attemptRepository = Objects.requireNonNull(attemptRepository, "attemptRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
    }

    public PaymentAttemptResponse initiateHttp(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            HttpServletRequest httpRequest,
            String rawIdempotencyKey) {
        enforceRateLimit(tenantId, httpRequest);
        List<String> guestTokens = orderPaymentAccessPort.readGuestOrderTokens(httpRequest);
        return initiate(actor, tenantId, orderId, guestTokens, rawIdempotencyKey);
    }

    public PaymentAttemptResponse initiate(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            List<String> rawGuestOrderTokens,
            String rawIdempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        String idempotencyKey = validateIdempotencyKey(rawIdempotencyKey);
        String keyHash = sha256Hex(idempotencyKey);
        String leaseOwner = "node:" + UUID.randomUUID();

        // Transaction A: validate ownership/holds, acquire/reuse attempt & initiation lease, commit before HTTP I/O.
        // Uses READ COMMITTED + pg_advisory_xact_lock + FOR UPDATE so queued barrier waiters observe newly committed
        // attempts.
        PreparedPlan plan = tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> prepareInTx(actor, tenantId, orderId, rawGuestOrderTokens, keyHash, leaseOwner));

        if (plan instanceof PreparedPlan.ReturnExisting existing) {
            return PaymentAttemptResponse.fromAttempt(
                    existing.attempt(), existing.publicKeyId(), existing.reused(), existing.idempotentReplay());
        }
        assertOutsideTransaction();

        if (plan instanceof PreparedPlan.CreateProviderOrder createPlan) {
            return executeCreateAndPersistOutcome(createPlan);
        }
        PreparedPlan.ReconcileAttempt reconcilePlan = (PreparedPlan.ReconcileAttempt) plan;
        return executeReceiptReconciliation(reconcilePlan);
    }

    private PreparedPlan prepareInTx(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            List<String> rawGuestOrderTokens,
            String keyHash,
            String leaseOwner) {
        TenantRecord tenant = tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Storefront tenant was not found."));
        if (tenant.status() != TenantStatus.ACTIVE) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANT_SUSPENDED, "Storefront tenant cannot initiate payments right now.");
        }

        PayableOrderContext orderCtx = orderPaymentAccessPort.authorizeAndInspectForPayment(
                actor, tenantId, orderId, rawGuestOrderTokens, properties.minRemainingHold(), true);
        Order order = orderCtx.order();
        String actorScope = orderCtx.actorScope();
        String requestHash = sha256Hex("pay-init-v1|" + tenantId + "|" + actorScope + "|" + orderId);

        idempotencyPort.acquireOperationLock(tenantId, actorScope, OPERATION_INITIATE_PAYMENT, keyHash);
        IdempotencyBeginOutcome idemp = idempotencyPort.beginOrReplay(
                tenantId,
                actorScope,
                OPERATION_INITIATE_PAYMENT,
                keyHash,
                requestHash,
                orderCtx.dbNow(),
                Duration.ofDays(7));

        if (!orderCtx.prepaidPendingStatus()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Order is not eligible for prepaid payment initiation (status=" + order.status() + ").");
        }
        if (!orderCtx.holdActive()) {
            throw CommerceOsException.of(ApiErrorCode.STOCK_UNAVAILABLE, orderCtx.holdFailureReason());
        }

        PaymentMode expectedMode = order.testOrder() ? PaymentMode.TEST : PaymentMode.LIVE;
        PaymentConnection activeConn = connectionRepository
                .lockActiveByTenantProviderAndModeForUpdate(tenantId, PaymentProvider.RAZORPAY, expectedMode)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.PAYMENT_CONNECTION_UNAVAILABLE,
                        "Merchant has not configured an active " + expectedMode + " payment connection."));

        attemptRepository.acquireOrderLock(tenantId, orderId);
        List<PaymentAttempt> existing = attemptRepository.lockByOrderIdForUpdate(tenantId, orderId);
        if (idemp.replayed() && idemp.existingResourceId() != null) {
            PaymentAttempt replayAttempt = attemptRepository
                    .findById(tenantId, idemp.existingResourceId())
                    .orElse(null);
            if (replayAttempt != null
                    && replayAttempt.state().isPayableThroughCheckout()
                    && (!replayAttempt.isAttemptExpired(orderCtx.dbNow())
                            || replayAttempt.state() != PaymentAttemptState.PENDING)) {
                String publicKey = decryptPublicKeyForAttempt(tenantId, replayAttempt);
                return new PreparedPlan.ReturnExisting(replayAttempt, publicKey, true, true);
            }
        }

        return coordinateExistingAttemptsOrCreate(
                orderCtx, activeConn, existing, idemp.recordId(), requestHash, leaseOwner, actorScope);
    }

    private PreparedPlan coordinateExistingAttemptsOrCreate(
            PayableOrderContext orderCtx,
            PaymentConnection activeConn,
            List<PaymentAttempt> existing,
            UUID idempRecordId,
            String requestHash,
            String leaseOwner,
            String actorScope) {
        if (!existing.isEmpty()) {
            PreparedPlan handled =
                    handleExistingAttempt(orderCtx, existing.getFirst(), idempRecordId, leaseOwner, actorScope);
            if (handled != null) {
                return handled;
            }
        }
        return createFreshAttempt(orderCtx, activeConn, existing, idempRecordId, requestHash, leaseOwner, actorScope);
    }

    private PreparedPlan handleExistingAttempt(
            PayableOrderContext orderCtx,
            PaymentAttempt latest,
            UUID idempRecordId,
            String leaseOwner,
            String actorScope) {
        Order order = orderCtx.order();
        PaymentMode expectedMode = order.testOrder() ? PaymentMode.TEST : PaymentMode.LIVE;
        if (latest.mode() != expectedMode) {
            throw CommerceOsException.conflict("Existing payment attempt mode conflicts with order mode.");
        }
        return switch (latest.state()) {
            case AUTHORIZED, CAPTURED -> {
                String pubKey = decryptPublicKeyForAttempt(order.tenantId(), latest);
                yield new PreparedPlan.ReturnExisting(latest, pubKey, true, false);
            }
            case PENDING -> handlePendingAttempt(orderCtx.dbNow(), latest, idempRecordId, leaseOwner, actorScope);
            case CREATED -> buildLeaseCreationPlan(latest, leaseOwner, orderCtx.dbNow(), idempRecordId, actorScope);
            case INITIATING -> handleInitiatingAttempt(orderCtx.dbNow(), latest, leaseOwner, idempRecordId, actorScope);
            case FAILED, EXPIRED -> {
                if (latest.outcomeUncertainty().blocksBlindRetry()) {
                    yield prepareUncertainRecovery(latest, leaseOwner, orderCtx.dbNow(), idempRecordId, actorScope);
                }
                yield null;
            }
        };
    }

    private PreparedPlan handlePendingAttempt(
            Instant dbNow, PaymentAttempt latest, UUID idempRecordId, String leaseOwner, String actorScope) {
        UUID tenantId = latest.tenantId();
        if (!latest.isAttemptExpired(dbNow)) {
            idempotencyPort.markCompleted(tenantId, idempRecordId, latest.id(), dbNow);
            String pubKey = decryptPublicKeyForAttempt(tenantId, latest);
            return new PreparedPlan.ReturnExisting(latest, pubKey, true, false);
        }
        if (latest.providerOrderCreated()) {
            return buildReconcilePlan(latest, leaseOwner, dbNow, idempRecordId, actorScope, true);
        }
        attemptRepository.markExpired(
                tenantId, latest.id(), latest.version(), "Attempt window elapsed before gateway order.", dbNow);
        return null;
    }

    private PreparedPlan handleInitiatingAttempt(
            Instant dbNow, PaymentAttempt latest, String leaseOwner, UUID idempRecordId, String actorScope) {
        if (!latest.isLeaseExpired(dbNow)) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_INITIATION_IN_PROGRESS,
                    "Payment initiation is already in progress for this order.");
        }
        return buildReconcilePlan(latest, leaseOwner, dbNow, idempRecordId, actorScope, false);
    }

    private PreparedPlan buildLeaseCreationPlan(
            PaymentAttempt existing, String leaseOwner, Instant dbNow, UUID idempRecordId, String actorScope) {
        PaymentAttempt leased = acquireReconciliationLease(existing, leaseOwner, dbNow);
        PaymentConnection conn = loadMatchedConnection(existing.tenantId(), leased);
        PaymentCredentialsPayload creds = decryptConnectionCredentials(conn);
        return new PreparedPlan.CreateProviderOrder(leased, conn, creds, idempRecordId, actorScope);
    }

    private PreparedPlan buildReconcilePlan(
            PaymentAttempt existing,
            String leaseOwner,
            Instant dbNow,
            UUID idempRecordId,
            String actorScope,
            boolean expirePendingAfterCheck) {
        PaymentAttempt leased = acquireReconciliationLease(existing, leaseOwner, dbNow);
        PaymentConnection conn = loadMatchedConnection(existing.tenantId(), leased);
        PaymentCredentialsPayload creds = decryptConnectionCredentials(conn);
        return new PreparedPlan.ReconcileAttempt(
                leased, conn, creds, idempRecordId, actorScope, expirePendingAfterCheck);
    }

    private PreparedPlan createFreshAttempt(
            PayableOrderContext orderCtx,
            PaymentConnection activeConn,
            List<PaymentAttempt> existing,
            UUID idempRecordId,
            String requestHash,
            String leaseOwner,
            String actorScope) {
        Order order = orderCtx.order();
        Instant dbNow = orderCtx.dbNow();
        UUID tenantId = order.tenantId();
        int nextAttemptNum = existing.isEmpty() ? 1 : existing.getFirst().attemptNumber() + 1;
        Instant attemptExpiresAt = computeBoundedAttemptExpiry(dbNow, orderCtx.holdExpiresAt());
        long nextGen = 1L;
        PaymentAttempt fresh = new PaymentAttempt(
                UUID.randomUUID(),
                tenantId,
                order.id(),
                activeConn.id(),
                activeConn.connectionRef(),
                activeConn.credentialVersion(),
                activeConn.provider(),
                activeConn.mode(),
                activeConn.externalAccountId(),
                nextAttemptNum,
                PaymentReceiptPolicy.deriveLocalOperationKey(tenantId, order.id(), nextAttemptNum),
                requestHash,
                null,
                null,
                null,
                false,
                null,
                PaymentAttemptState.INITIATING,
                PaymentOutcomeUncertainty.NONE,
                order.grandTotalPaise(),
                order.currency(),
                leaseOwner,
                nextGen,
                dbNow.plus(properties.leaseDuration()),
                0,
                false,
                null,
                null,
                attemptExpiresAt,
                1L,
                dbNow,
                dbNow);
        attemptRepository.insert(fresh);
        PaymentCredentialsPayload creds = decryptConnectionCredentials(activeConn);
        return new PreparedPlan.CreateProviderOrder(fresh, activeConn, creds, idempRecordId, actorScope);
    }

    private PreparedPlan prepareUncertainRecovery(
            PaymentAttempt latest, String leaseOwner, Instant dbNow, UUID idempRecordId, String actorScope) {
        if (latest.outcomeUncertainty() == PaymentOutcomeUncertainty.AMBIGUOUS_MULTIPLE_MATCHES
                || latest.reconcileAttempts() >= properties.maxReconcileAttempts()) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED,
                    "Previous payment initiation requires operational reconciliation before retry.");
        }
        PaymentAttempt leased = acquireReconciliationLease(latest, leaseOwner, dbNow);
        PaymentConnection conn = loadMatchedConnection(latest.tenantId(), leased);
        PaymentCredentialsPayload creds = decryptConnectionCredentials(conn);
        return new PreparedPlan.ReconcileAttempt(leased, conn, creds, idempRecordId, actorScope, false);
    }

    private PaymentAttempt acquireReconciliationLease(PaymentAttempt current, String leaseOwner, Instant dbNow) {
        long nextGen = current.leaseGeneration() + 1L;
        Instant nextUntil = dbNow.plus(properties.leaseDuration());
        int updated = attemptRepository.acquireLease(
                current.tenantId(), current.id(), current.version(), leaseOwner, nextGen, nextUntil, dbNow);
        if (updated != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_INITIATION_IN_PROGRESS,
                    "Concurrent payment reconciliation lease acquisition detected.");
        }
        return attemptRepository.findById(current.tenantId(), current.id()).orElseThrow();
    }

    private PaymentAttemptResponse executeCreateAndPersistOutcome(PreparedPlan.CreateProviderOrder plan) {
        PaymentAttempt attempt = plan.attempt();
        CreateOrderOutcome outcome = providerPort.createOrder(new CreateProviderOrderCommand(
                attempt.tenantId(),
                attempt.orderId(),
                attempt.id(),
                attempt.mode(),
                plan.credentials(),
                attempt.expectedAmountPaise(),
                attempt.currency(),
                attempt.localOperationKey()));

        if (outcome instanceof CreateOrderOutcome.Created created) {
            PaymentAttempt persisted = persistOutcomeWithFence(
                    plan,
                    PaymentAttemptState.PENDING,
                    PaymentOutcomeUncertainty.NONE,
                    created.providerOrderId(),
                    true,
                    attempt.reconcileAttempts(),
                    null,
                    null,
                    true);
            return PaymentAttemptResponse.fromAttempt(
                    persisted, plan.credentials().keyId(), false, false);
        }

        if (outcome instanceof CreateOrderOutcome.DefinitiveRejection rejected) {
            persistOutcomeWithFence(
                    plan,
                    PaymentAttemptState.FAILED,
                    PaymentOutcomeUncertainty.NONE,
                    null,
                    false,
                    attempt.reconcileAttempts(),
                    rejected.safeCode(),
                    rejected.safeReason(),
                    false);
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_CONFIGURATION_INVALID,
                    SafeMetadataSanitizer.sanitizeSummary(rejected.safeReason(), 240));
        }

        // Timeout or unknown transport failure -> attempt receipt reconciliation outside TX before giving up.
        return executeReceiptReconciliation(new PreparedPlan.ReconcileAttempt(
                attempt, plan.connection(), plan.credentials(), plan.idempRecordId(), plan.actorScope(), false));
    }

    private PaymentAttemptResponse executeReceiptReconciliation(PreparedPlan.ReconcileAttempt plan) {
        assertOutsideTransaction();
        PaymentAttempt attempt = plan.attempt();
        UUID tenantId = attempt.tenantId();
        int nextReconcileCount = attempt.reconcileAttempts() + 1;

        if (plan.expirePendingAfterCheck() && attempt.providerOrderId() != null) {
            return reconcileExpiredPendingAttempt(plan, nextReconcileCount);
        }

        FindOrdersOutcome lookup =
                providerPort.findOrdersByReceipt(attempt.mode(), plan.credentials(), attempt.localOperationKey());

        if (lookup instanceof FindOrdersOutcome.LookupFailed failed) {
            persistOutcomeWithFence(
                    plan,
                    PaymentAttemptState.FAILED,
                    PaymentOutcomeUncertainty.RECONCILIATION_FAILED,
                    null,
                    attempt.providerOrderCreated(),
                    nextReconcileCount,
                    failed.safeCode(),
                    failed.safeReason(),
                    false);
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED,
                    "Payment initiation status is uncertain and awaiting reconciliation.");
        }

        List<ProviderOrderSummary> matched = filterExactMatches(((FindOrdersOutcome.Found) lookup).items(), attempt);

        if (matched.size() == 1) {
            ProviderOrderSummary recovered = matched.getFirst();
            PaymentAttempt persisted = persistOutcomeWithFence(
                    plan,
                    PaymentAttemptState.PENDING,
                    PaymentOutcomeUncertainty.NONE,
                    recovered.providerOrderId(),
                    true,
                    nextReconcileCount,
                    null,
                    null,
                    true);
            return PaymentAttemptResponse.fromAttempt(
                    persisted, plan.credentials().keyId(), true, false);
        }

        if (matched.size() > 1) {
            persistOutcomeWithFence(
                    plan,
                    PaymentAttemptState.FAILED,
                    PaymentOutcomeUncertainty.AMBIGUOUS_MULTIPLE_MATCHES,
                    null,
                    true,
                    nextReconcileCount,
                    "AMBIGUOUS_MULTIPLE_PROVIDER_ORDERS",
                    "Multiple gateway orders matched receipt " + attempt.localOperationKey(),
                    false);
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED,
                    "Multiple gateway orders matched the same receipt; operational reconciliation required.");
        }

        // Zero matching orders found after timeout/uncertain execution: preserve ambiguity to prevent blind duplicate
        // creation.
        persistOutcomeWithFence(
                plan,
                PaymentAttemptState.FAILED,
                PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                null,
                attempt.providerOrderCreated(),
                nextReconcileCount,
                "RECEIPT_LOOKUP_ZERO_MATCHES",
                "Timeout recovery lookup returned zero matching gateway orders; blind retry blocked.",
                false);
        throw CommerceOsException.of(
                ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED,
                "Payment initiation outcome could not be confirmed; safe retry requires reconciliation.");
    }

    private PaymentAttemptResponse reconcileExpiredPendingAttempt(
            PreparedPlan.ReconcileAttempt plan, int nextReconcileCount) {
        PaymentAttempt attempt = plan.attempt();
        FetchOrderPaymentsOutcome orderPayments =
                providerPort.fetchPaymentsForOrder(attempt.mode(), plan.credentials(), attempt.providerOrderId());
        if (orderPayments instanceof FetchOrderPaymentsOutcome.LookupFailed failed) {
            persistOutcomeWithFence(
                    plan,
                    PaymentAttemptState.FAILED,
                    PaymentOutcomeUncertainty.RECONCILIATION_FAILED,
                    attempt.providerOrderId(),
                    true,
                    nextReconcileCount,
                    failed.safeCode(),
                    failed.safeReason(),
                    false);
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED,
                    "Unable to verify prior expired gateway order payment activity.");
        }
        List<ProviderPaymentSummary> payments = ((FetchOrderPaymentsOutcome.Found) orderPayments).payments();
        boolean hasAuthorizedOrCaptured = payments.stream()
                .anyMatch(p -> "authorized".equalsIgnoreCase(p.status()) || "captured".equalsIgnoreCase(p.status()));
        if (hasAuthorizedOrCaptured) {
            persistOutcomeWithFence(
                    plan,
                    PaymentAttemptState.AUTHORIZED,
                    PaymentOutcomeUncertainty.NONE,
                    attempt.providerOrderId(),
                    true,
                    nextReconcileCount,
                    null,
                    null,
                    true);
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED,
                    "Existing gateway order already recorded authorized/captured payment; retry blocked.");
        }
        persistOutcomeWithFence(
                plan,
                PaymentAttemptState.EXPIRED,
                PaymentOutcomeUncertainty.NONE,
                attempt.providerOrderId(),
                true,
                nextReconcileCount,
                "ATTEMPT_WINDOW_EXPIRED",
                "Prior payment attempt expired without payment activity.",
                false);
        throw CommerceOsException.conflict("Prior payment attempt expired cleanly; retry initiation to proceed.");
    }

    private PaymentAttempt persistOutcomeWithFence(
            PreparedPlan plan,
            PaymentAttemptState targetState,
            PaymentOutcomeUncertainty uncertainty,
            String providerOrderId,
            boolean providerOrderCreated,
            int reconcileAttempts,
            String failureCode,
            String failureReason,
            boolean markIdempComplete) {
        PaymentAttempt attempt = plan.attempt();
        UUID tenantId = attempt.tenantId();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            int updated = attemptRepository.completeInitiationWithLeaseFence(
                    tenantId,
                    attempt.id(),
                    attempt.leaseOwner(),
                    attempt.leaseGeneration(),
                    targetState,
                    uncertainty,
                    providerOrderId,
                    providerOrderCreated,
                    reconcileAttempts,
                    SafeMetadataSanitizer.sanitizeSummary(failureCode, 64),
                    SafeMetadataSanitizer.sanitizeSummary(failureReason, 255),
                    dbNow);
            if (updated != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PAYMENT_INITIATION_IN_PROGRESS,
                        "Payment lease ownership changed before provider outcome could be saved.");
            }
            if (markIdempComplete) {
                idempotencyPort.markCompleted(tenantId, plan.idempRecordId(), attempt.id(), dbNow);
            }
            PaymentAttempt saved =
                    attemptRepository.findById(tenantId, attempt.id()).orElseThrow();
            recordAttemptAudit(
                    saved, plan.actorScope(), failureCode == null ? AuditResult.SUCCESS : AuditResult.FAILURE, dbNow);
            return saved;
        });
    }

    private List<ProviderOrderSummary> filterExactMatches(List<ProviderOrderSummary> items, PaymentAttempt attempt) {
        return items.stream()
                .filter(o -> attempt.localOperationKey().equals(o.receipt())
                        && o.amountPaise() == attempt.expectedAmountPaise()
                        && attempt.currency().equalsIgnoreCase(o.currency())
                        && o.providerOrderId() != null
                        && !o.providerOrderId().isBlank())
                .toList();
    }

    private String decryptPublicKeyForAttempt(UUID tenantId, PaymentAttempt attempt) {
        PaymentConnection conn = loadMatchedConnection(tenantId, attempt);
        PaymentCredentialsPayload creds = decryptConnectionCredentials(conn);
        return creds.keyId();
    }

    private PaymentConnection loadMatchedConnection(UUID tenantId, PaymentAttempt attempt) {
        PaymentConnection conn = connectionRepository
                .findById(tenantId, attempt.connectionId())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.PAYMENT_CONNECTION_UNAVAILABLE, "Attempt payment connection not found."));
        if (conn.provider() != attempt.provider()
                || conn.mode() != attempt.mode()
                || !conn.externalAccountId().equals(attempt.expectedExternalAccountId())) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_CONFIGURATION_INVALID,
                    "Stored connection metadata does not match payment attempt snapshot.");
        }
        return conn;
    }

    private PaymentCredentialsPayload decryptConnectionCredentials(PaymentConnection conn) {
        return cryptoService.decryptCredentials(
                conn.tenantId(),
                conn.id(),
                conn.credentialVersion(),
                conn.webhookSecretVersion(),
                conn.mode(),
                conn.encryptedCredentials(),
                conn.encryptedWebhookSecret());
    }

    private void recordAttemptAudit(PaymentAttempt a, String actorScope, AuditResult result, Instant now) {
        Map<String, Object> safeMeta = new LinkedHashMap<>();
        safeMeta.put("attemptId", a.id().toString());
        safeMeta.put("orderId", a.orderId().toString());
        safeMeta.put("connectionRef", a.connectionRef());
        safeMeta.put("mode", a.mode().name());
        safeMeta.put("state", a.state().name());
        safeMeta.put("uncertainty", a.outcomeUncertainty().name());
        safeMeta.put("expectedAmountPaise", a.expectedAmountPaise());
        safeMeta.put("hasProviderOrderId", a.providerOrderId() != null);
        auditRecorder.recordTenant(new TenantAuditEntry(
                a.tenantId(),
                actorScope,
                ActorType.SHOPPER,
                null,
                "PAYMENT_ATTEMPT_INITIATION_" + a.state().name(),
                "payment_attempt:" + a.id(),
                result,
                safeMeta,
                now,
                MDC.get("correlationId")));
    }

    private Instant computeBoundedAttemptExpiry(Instant dbNow, Instant holdExpiresAt) {
        Instant byConfig = dbNow.plus(properties.attemptTtl());
        if (holdExpiresAt != null && holdExpiresAt.isBefore(byConfig)) {
            return holdExpiresAt.isAfter(dbNow) ? holdExpiresAt : dbNow;
        }
        return byConfig;
    }

    private void enforceRateLimit(UUID tenantId, HttpServletRequest request) {
        if (request == null) {
            return;
        }
        rateLimiter.checkTenantIpLimit(
                "payments:init",
                tenantId,
                request,
                properties.rateLimit().maxRequestsPerIp(),
                properties.rateLimit().window(),
                properties.rateLimit().outagePolicy());
    }

    private static void assertOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "External payment provider I/O must never run inside an active transaction");
        }
    }

    private static String validateIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header is required.",
                    List.of(new FieldViolation("/Idempotency-Key", "Header must not be blank", "REQUIRED")));
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key exceeds max length.",
                    List.of(new FieldViolation("/Idempotency-Key", "Max length is 128", "TOO_LONG")));
        }
        return trimmed;
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private sealed interface PreparedPlan
            permits PreparedPlan.ReturnExisting, PreparedPlan.CreateProviderOrder, PreparedPlan.ReconcileAttempt {
        PaymentAttempt attempt();

        UUID idempRecordId();

        String actorScope();

        record ReturnExisting(PaymentAttempt attempt, String publicKeyId, boolean reused, boolean idempotentReplay)
                implements PreparedPlan {
            @Override
            public UUID idempRecordId() {
                return null;
            }

            @Override
            public String actorScope() {
                return null;
            }
        }

        record CreateProviderOrder(
                PaymentAttempt attempt,
                PaymentConnection connection,
                PaymentCredentialsPayload credentials,
                UUID idempRecordId,
                String actorScope)
                implements PreparedPlan {}

        record ReconcileAttempt(
                PaymentAttempt attempt,
                PaymentConnection connection,
                PaymentCredentialsPayload credentials,
                UUID idempRecordId,
                String actorScope,
                boolean expirePendingAfterCheck)
                implements PreparedPlan {}
    }
}
