package com.commerceos.platformops.application;

import com.commerceos.platformops.application.MerchantSubscriptionDtos.InitiateSubscriptionChangeRequest;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.SubscriptionOperationResponse;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateProviderSubscriptionCommand;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.ProviderSubscriptionSnapshot;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository.BillingOperationRecord;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.SubscriptionDetailRecord;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Orchestrates isolated platform SaaS subscription initiation using short lease transactions and
 * out-of-transaction provider I/O. Never activates a subscription from initiation alone, never
 * touches merchant commerce payments, and resolves runtime gate status via {@link EntitlementChecker}.
 */
@Service
public class MerchantSubscriptionInitiationService {

    private static final HexFormat HEX = HexFormat.of();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final TenantDirectory tenantDirectory;
    private final PlanCatalogService planCatalogService;
    private final SubscriptionJdbcRepository subscriptionRepository;
    private final SubscriptionBillingOperationJdbcRepository operationRepository;
    private final PlatformSubscriptionProviderPort providerPort;
    private final PlatformBillingProperties billingProperties;
    private final EntitlementChecker entitlementChecker;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public MerchantSubscriptionInitiationService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            TenantDirectory tenantDirectory,
            PlanCatalogService planCatalogService,
            SubscriptionJdbcRepository subscriptionRepository,
            SubscriptionBillingOperationJdbcRepository operationRepository,
            PlatformSubscriptionProviderPort providerPort,
            PlatformBillingProperties billingProperties,
            EntitlementChecker entitlementChecker,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.planCatalogService = Objects.requireNonNull(planCatalogService, "planCatalogService must not be null");
        this.subscriptionRepository =
                Objects.requireNonNull(subscriptionRepository, "subscriptionRepository must not be null");
        this.operationRepository = Objects.requireNonNull(operationRepository, "operationRepository must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
        this.billingProperties = Objects.requireNonNull(billingProperties, "billingProperties must not be null");
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public SubscriptionOperationResponse initiatePlanChange(
            AuthenticatedActor actor, UUID tenantId, String idempotencyKey, InitiateSubscriptionChangeRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Subscription initiation must run outside ambient DB transactions.");
        }
        String cleanKey = validateIdempotencyKey(idempotencyKey);
        AuthorizedMerchantWorkspace caller =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.BILLING_MANAGE);
        if (caller.systemRole() != SystemRole.OWNER) {
            throw CommerceOsException.forbidden("Only the workspace OWNER may initiate a SaaS subscription change.");
        }
        if (actor == null || !actor.mfaEnabled()) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED, "Authenticator MFA is required for billing changes.");
        }
        String traceId = MDC.get("traceId");
        String requestHash = canonicalRequestHash(request);
        String leaseOwner = "api-" + UUID.randomUUID().toString().substring(0, 8);

        PreparedInitiation prepared =
                prepareInTx(tenantId, caller.merchantUserId(), cleanKey, requestHash, request, leaseOwner);
        if (prepared.replay() != null) {
            return prepared.replay();
        }
        CreateSubscriptionOutcome outcome = callProviderOutOfTx(prepared.operation(), prepared.totalCount());
        return finalizeInTx(tenantId, caller.merchantUserId(), prepared.operation(), outcome, leaseOwner, traceId);
    }

    private PreparedInitiation prepareInTx(
            UUID tenantId,
            UUID userId,
            String opKey,
            String requestHash,
            InitiateSubscriptionChangeRequest request,
            String leaseOwner) {
        try {
            return tenantTxExecutor.executeInTenantTransaction(
                    tenantId, () -> prepareLocked(tenantId, userId, opKey, requestHash, request, leaseOwner));
        } catch (DataIntegrityViolationException ex) {
            throw CommerceOsException.conflict(
                    "Another subscription initiation is already in progress for this workspace.");
        }
    }

    private PreparedInitiation prepareLocked(
            UUID tenantId,
            UUID userId,
            String opKey,
            String requestHash,
            InitiateSubscriptionChangeRequest request,
            String leaseOwner) {
        TenantRecord tenant = tenantDirectory
                .lockTenantById(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant workspace not found."));
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANT_SUSPENDED,
                    "Suspended or archived workspaces cannot initiate SaaS subscriptions.");
        }

        Optional<BillingOperationRecord> existingOpt = operationRepository.findByOperationKey(tenantId, opKey);
        if (existingOpt.isPresent()) {
            BillingOperationRecord existing = existingOpt.get();
            if (!existing.requestHash().equals(requestHash)) {
                throw CommerceOsException.of(
                        ApiErrorCode.IDEMPOTENCY_CONFLICT,
                        "Idempotency-Key was already used with a different subscription request.");
            }
            return new PreparedInitiation(
                    null, 0, toResponse(existing, true, entitlementChecker.resolveEnforcementGateStatus(tenantId)));
        }

        Optional<BillingOperationRecord> activeOp = operationRepository.findActiveOperation(tenantId);
        if (activeOp.isPresent()) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_INITIATION_IN_PROGRESS,
                    "A subscription billing operation is already pending or requires reconciliation.");
        }

        Instant now = clock.instant();
        PlanDefinition plan = planCatalogService.resolveSelectablePlan(request.planCode(), request.planVersion(), now);
        String providerPlanId = billingProperties
                .resolveProviderPlanId(
                        plan.code(), plan.version(), plan.billingInterval().name())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.PAYMENT_CONFIGURATION_INVALID,
                        "No platform billing provider plan mapping is configured for "
                                + plan.code()
                                + " v"
                                + plan.version()
                                + "."));
        if (!billingProperties.enabled()) {
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_CONNECTION_UNAVAILABLE,
                    "Platform SaaS billing provider is not currently enabled.");
        }

        Optional<SubscriptionDetailRecord> currentSub = subscriptionRepository.lockEffectiveSubscriptionInTx(tenantId);
        String opKind = currentSub.isPresent() ? "CHANGE_PLAN" : "INITIATE_SUBSCRIPTION";
        Instant expiresAt = now.plus(billingProperties.authLinkExpiry());
        BillingOperationRecord inserted = operationRepository.insertInitiatingInTx(new BillingOperationRecord(
                UUID.randomUUID(),
                tenantId,
                currentSub.map(SubscriptionDetailRecord::id).orElse(null),
                opKey,
                requestHash,
                opKind,
                plan.id(),
                plan.code(),
                plan.version(),
                plan.billingInterval(),
                plan.currency(),
                plan.monthlyPricePaise(),
                plan.pricingProvisional(),
                billingProperties.provider(),
                billingProperties.environment(),
                providerPlanId,
                null,
                null,
                null,
                "INITIATING",
                null,
                null,
                null,
                leaseOwner,
                now.plus(billingProperties.initiationLeaseDuration()),
                1L,
                userId,
                expiresAt,
                null,
                1L,
                now,
                now));
        int totalCount = plan.billingInterval() == BillingInterval.ANNUAL
                ? billingProperties.totalCountAnnual()
                : billingProperties.totalCountMonthly();
        return new PreparedInitiation(inserted, totalCount, null);
    }

    private CreateSubscriptionOutcome callProviderOutOfTx(BillingOperationRecord op, int totalCount) {
        Map<String, String> notes = new LinkedHashMap<>();
        notes.put("commerceos_billing_op_id", op.id().toString());
        notes.put("commerceos_tenant_ref", op.tenantId().toString());
        notes.put("commerceos_plan_code", op.targetPlanCode());
        return providerPort.createSubscription(new CreateProviderSubscriptionCommand(
                op.id(), op.tenantId(), op.providerPlanId(), totalCount, op.expiresAt(), notes));
    }

    private SubscriptionOperationResponse finalizeInTx(
            UUID tenantId,
            UUID userId,
            BillingOperationRecord op,
            CreateSubscriptionOutcome outcome,
            String leaseOwner,
            String traceId) {
        Instant now = clock.instant();
        if (outcome instanceof CreateSubscriptionOutcome.Created created) {
            return finalizeCreated(tenantId, userId, op, created.snapshot(), leaseOwner, now, traceId);
        }
        if (outcome instanceof CreateSubscriptionOutcome.DefinitiveRejection rejected) {
            return finalizeRejected(tenantId, userId, op, rejected, leaseOwner, now, traceId);
        }
        CreateSubscriptionOutcome.AmbiguousFailure ambiguous = (CreateSubscriptionOutcome.AmbiguousFailure) outcome;
        finalizeAmbiguous(tenantId, userId, op, ambiguous, leaseOwner, now, traceId);
        throw CommerceOsException.of(
                ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED,
                "Subscription initiation outcome is uncertain and blocked pending reconciliation.");
    }

    private SubscriptionOperationResponse finalizeCreated(
            UUID tenantId,
            UUID userId,
            BillingOperationRecord op,
            ProviderSubscriptionSnapshot snap,
            String leaseOwner,
            Instant now,
            String traceId) {
        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                PlanDefinition plan = planCatalogService
                        .findPlanById(op.targetPlanId())
                        .orElseThrow(() -> new IllegalStateException("Target plan disappeared: " + op.targetPlanId()));
                UUID linkedSubId = subscriptionRepository.attachPendingInitiationInTx(
                        tenantId,
                        op.subscriptionId(),
                        op.id(),
                        plan,
                        op.provider(),
                        op.providerPlanId(),
                        op.providerEnvironment(),
                        snap.externalSubscriptionId(),
                        snap.status(),
                        now);
                BillingOperationRecord finalized = operationRepository
                        .finalizeAwaitingAuthInTx(
                                tenantId,
                                op.id(),
                                op.leaseGeneration(),
                                leaseOwner,
                                linkedSubId,
                                snap.externalSubscriptionId(),
                                snap.status(),
                                snap.shortUrl(),
                                now)
                        .orElseThrow(() -> CommerceOsException.conflict("Billing initiation lease was lost."));
                recordTermsHistory(tenantId, linkedSubId, plan, op, userId, snap.externalSubscriptionId(), now);
                recordAudit(
                        tenantId,
                        userId,
                        "SUBSCRIPTION_INITIATION_CREATED",
                        op.id(),
                        AuditResult.SUCCESS,
                        Map.of(
                                "planCode", op.targetPlanCode(),
                                "planVersion", op.targetPlanVersion(),
                                "providerStatus", snap.status(),
                                "externalSubscriptionId", snap.externalSubscriptionId()),
                        now,
                        traceId);
                return toResponse(finalized, false, entitlementChecker.resolveEnforcementGateStatus(tenantId));
            });
        } catch (DataIntegrityViolationException ex) {
            throw CommerceOsException.conflict("Provider subscription identifier collided with an existing record.");
        }
    }

    private SubscriptionOperationResponse finalizeRejected(
            UUID tenantId,
            UUID userId,
            BillingOperationRecord op,
            CreateSubscriptionOutcome.DefinitiveRejection rejected,
            String leaseOwner,
            Instant now,
            String traceId) {
        BillingOperationRecord finalized = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            BillingOperationRecord updated = operationRepository
                    .finalizeRejectedInTx(
                            tenantId,
                            op.id(),
                            op.leaseGeneration(),
                            leaseOwner,
                            rejected.safeCode(),
                            rejected.safeDetail(),
                            now)
                    .orElseThrow(() -> CommerceOsException.conflict("Billing initiation lease was lost."));
            recordAudit(
                    tenantId,
                    userId,
                    "SUBSCRIPTION_INITIATION_REJECTED",
                    op.id(),
                    AuditResult.FAILURE,
                    Map.of("planCode", op.targetPlanCode(), "failureCode", rejected.safeCode()),
                    now,
                    traceId);
            return updated;
        });
        return toResponse(finalized, false, entitlementChecker.resolveEnforcementGateStatus(tenantId));
    }

    private void finalizeAmbiguous(
            UUID tenantId,
            UUID userId,
            BillingOperationRecord op,
            CreateSubscriptionOutcome.AmbiguousFailure ambiguous,
            String leaseOwner,
            Instant now,
            String traceId) {
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            operationRepository.finalizeOutcomeUnknownInTx(
                    tenantId,
                    op.id(),
                    op.leaseGeneration(),
                    leaseOwner,
                    ambiguous.uncertaintyReason(),
                    ambiguous.safeCode(),
                    ambiguous.safeDetail(),
                    now);
            recordAudit(
                    tenantId,
                    userId,
                    "SUBSCRIPTION_INITIATION_OUTCOME_UNKNOWN",
                    op.id(),
                    AuditResult.FAILURE,
                    Map.of(
                            "planCode", op.targetPlanCode(),
                            "uncertaintyReason", ambiguous.uncertaintyReason(),
                            "failureCode", ambiguous.safeCode()),
                    now,
                    traceId);
        });
    }

    private void recordTermsHistory(
            UUID tenantId,
            UUID subId,
            PlanDefinition plan,
            BillingOperationRecord op,
            UUID userId,
            String extSubId,
            Instant now) {
        Instant periodEnd =
                op.expiresAt() != null && op.expiresAt().isAfter(now) ? op.expiresAt() : now.plusSeconds(86_400L);
        String prevState = op.subscriptionId() == null ? null : "EXISTING_EFFECTIVE";
        String newState = op.subscriptionId() == null ? "PENDING_AUTHORIZATION" : "PENDING_AUTHORIZATION";
        if (prevState != null) {
            SubscriptionDetailRecord cur =
                    subscriptionRepository.findEffectiveOrLatestDetail(tenantId).orElse(null);
            prevState = cur == null ? null : cur.state().name();
            newState = cur == null ? "PENDING_AUTHORIZATION" : cur.state().name();
        }
        subscriptionRepository.insertTermsHistoryInTx(
                tenantId,
                subId,
                "CONVERSION_INITIATED",
                plan,
                now,
                periodEnd,
                prevState,
                newState,
                extSubId,
                ActorType.MERCHANT_USER.name(),
                userId.toString(),
                "Platform subscription authorization initiated",
                now);
    }

    private void recordAudit(
            UUID tenantId,
            UUID userId,
            String action,
            UUID opId,
            AuditResult result,
            Map<String, Object> metadata,
            Instant now,
            String traceId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                userId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "subscription_billing_op:" + opId,
                result,
                metadata,
                now,
                traceId));
    }

    private static SubscriptionOperationResponse toResponse(
            BillingOperationRecord op, boolean idempotentReplay, String gateStatus) {
        return new SubscriptionOperationResponse(
                op.id(),
                op.subscriptionId(),
                op.operationKind(),
                op.status(),
                op.targetPlanCode(),
                op.targetPlanVersion(),
                op.billingInterval().name(),
                op.currency(),
                op.unitPricePaise(),
                op.pricingProvisional(),
                op.provider(),
                op.providerEnvironment(),
                op.externalSubscriptionId(),
                op.providerStatus(),
                op.authorizationUrl(),
                op.failureCode(),
                op.failureDetail(),
                op.expiresAt(),
                idempotentReplay,
                gateStatus);
    }

    private static String validateIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.VALIDATION_FAILED, "Idempotency-Key header is required for billing changes.");
        }
        String clean = raw.trim();
        if (clean.length() > 128 || !clean.chars().allMatch(ch -> ch >= 0x21 && ch <= 0x7E)) {
            throw CommerceOsException.of(
                    ApiErrorCode.VALIDATION_FAILED, "Idempotency-Key must be 1..128 printable ASCII characters.");
        }
        return clean;
    }

    private static String canonicalRequestHash(InitiateSubscriptionChangeRequest req) {
        String canonical = (req.planCode() == null ? "" : req.planCode().trim().toUpperCase(Locale.ROOT))
                + "|"
                + (req.planVersion() == null ? "latest" : req.planVersion());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record PreparedInitiation(
            BillingOperationRecord operation, int totalCount, SubscriptionOperationResponse replay) {}
}
