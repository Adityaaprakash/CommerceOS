package com.commerceos.customers.application;

import com.commerceos.customers.application.CustomerDtos.CustomerAddressResponse;
import com.commerceos.customers.application.CustomerDtos.CustomerProfileResponse;
import com.commerceos.customers.application.CustomerDtos.ExportIdentitySummary;
import com.commerceos.customers.application.CustomerDtos.PersonalDataExportResponse;
import com.commerceos.customers.application.CustomerDtos.PrivacyRequestPageResponse;
import com.commerceos.customers.application.CustomerDtos.PrivacyRequestResponse;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.CustomerDtos.SubmitPrivacyRequest;
import com.commerceos.customers.application.CustomerPrivacyParticipant.PropagationOutcome;
import com.commerceos.customers.domain.CustomerInputPolicy;
import com.commerceos.customers.domain.CustomerPrivacyPolicy;
import com.commerceos.customers.domain.CustomerRecord;
import com.commerceos.customers.domain.PrivacyDecision;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.customers.domain.PrivacyRequestRecord;
import com.commerceos.customers.domain.PrivacyRequestStatus;
import com.commerceos.customers.domain.PrivacyRequestType;
import com.commerceos.customers.domain.PrivacyVerificationMethod;
import com.commerceos.customers.internal.persistence.CustomerAddressJdbcRepository;
import com.commerceos.customers.internal.persistence.CustomerCursorCodec;
import com.commerceos.customers.internal.persistence.CustomerJdbcRepository;
import com.commerceos.customers.internal.persistence.PrivacyRequestJdbcRepository;
import com.commerceos.identity.application.PlatformIdentityLookupService;
import com.commerceos.identity.application.PlatformIdentityLookupService.PlatformOperatorSummary;
import com.commerceos.identity.application.ShopperIdentityPort;
import com.commerceos.identity.application.ShopperIdentityPort.ShopperIdentityView;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.StepUpVerifier;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.WorkspacePermission;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * Application service orchestrating tenant-scoped DPDP privacy request submission, idempotent
 * deduplication, personal data export foundation, authorized merchant/continuity processing,
 * cascaded anonymization, and transactional outbox publication.
 *
 * <p>Global lock order: {@code tenants (FOR SHARE) -> customers (FOR UPDATE) -> customer_addresses ->
 * privacy_requests (FOR UPDATE) -> shopper_identities (FOR UPDATE)}.
 */
@Service
public class PrivacyRequestService {

    private static final String SCOPE_SHOPPER = "SHOPPER_PRIVACY";
    private static final String SCOPE_MERCHANT = "MERCHANT_PRIVACY";
    private static final Duration PRIVACY_SLA = Duration.ofDays(30);
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(15);
    private static final int RATE_LIMIT_MAX_REQUESTS = 10;

    private final CustomerJdbcRepository customerRepository;
    private final CustomerAddressJdbcRepository addressRepository;
    private final PrivacyRequestJdbcRepository privacyRequestRepository;
    private final CustomerInitializationService initializationService;
    private final ShopperIdentityPort shopperIdentityPort;
    private final PlatformIdentityLookupService platformIdentityLookup;
    private final StepUpVerifier stepUpVerifier;
    private final TenantDirectory tenantDirectory;
    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PublicRateLimiter publicRateLimiter;
    private final OutboxPublisher outboxPublisher;
    private final AuditRecorder auditRecorder;
    private final CustomerCursorCodec cursorCodec;
    private final List<CustomerPrivacyParticipant> privacyParticipants;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public PrivacyRequestService(
            CustomerJdbcRepository customerRepository,
            CustomerAddressJdbcRepository addressRepository,
            PrivacyRequestJdbcRepository privacyRequestRepository,
            CustomerInitializationService initializationService,
            ShopperIdentityPort shopperIdentityPort,
            PlatformIdentityLookupService platformIdentityLookup,
            StepUpVerifier stepUpVerifier,
            TenantDirectory tenantDirectory,
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            PublicRateLimiter publicRateLimiter,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            CustomerCursorCodec cursorCodec,
            ObjectProvider<List<CustomerPrivacyParticipant>> privacyParticipantsProvider,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.customerRepository = Objects.requireNonNull(customerRepository, "customerRepository must not be null");
        this.addressRepository = Objects.requireNonNull(addressRepository, "addressRepository must not be null");
        this.privacyRequestRepository =
                Objects.requireNonNull(privacyRequestRepository, "privacyRequestRepository must not be null");
        this.initializationService =
                Objects.requireNonNull(initializationService, "initializationService must not be null");
        this.shopperIdentityPort = Objects.requireNonNull(shopperIdentityPort, "shopperIdentityPort must not be null");
        this.platformIdentityLookup =
                Objects.requireNonNull(platformIdentityLookup, "platformIdentityLookup must not be null");
        this.stepUpVerifier = Objects.requireNonNull(stepUpVerifier, "stepUpVerifier must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.publicRateLimiter = Objects.requireNonNull(publicRateLimiter, "publicRateLimiter must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        List<CustomerPrivacyParticipant> participants =
                privacyParticipantsProvider == null ? null : privacyParticipantsProvider.getIfAvailable();
        this.privacyParticipants = participants == null ? List.of() : List.copyOf(participants);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public PrivacyRequestResponse submitForShopper(
            AuthenticatedActor actor, UUID tenantId, SubmitPrivacyRequest request, HttpServletRequest httpRequest) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        Objects.requireNonNull(request, "request must not be null");
        publicRateLimiter.checkTenantIpLimit(
                "privacy-submit",
                tenantId,
                httpRequest,
                RATE_LIMIT_MAX_REQUESTS,
                RATE_LIMIT_WINDOW,
                OutagePolicy.LOCAL_FALLBACK);

        ValidatedSubmission clean = validateSubmission(request);
        Instant now = clock.instant();

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord ensured = initializationService.ensureCustomerInCurrentTx(tenantId, actor.userId());
            CustomerRecord lockedCustomer = customerRepository
                    .lockById(tenantId, ensured.id())
                    .orElseThrow(() -> CommerceOsException.notFound("Customer profile was not found."));

            Optional<PrivacyRequestRecord> existingOp =
                    privacyRequestRepository.findByOperationKey(tenantId, clean.operationKey());
            if (existingOp.isPresent()) {
                return resolveIdempotentReplay(
                        existingOp.get(), lockedCustomer.id(), clean.type(), clean.correctionNote());
            }
            ensureEligibleForPrivacySubmission(lockedCustomer);
            if (privacyRequestRepository.hasActiveRequestOfType(tenantId, lockedCustomer.id(), clean.type())) {
                throw CommerceOsException.of(
                        ApiErrorCode.CONFLICT,
                        "An active privacy request of type " + clean.type().name() + " already exists.");
            }

            PrivacyRequestRecord candidate = buildVerifiedRequest(
                    tenantId,
                    lockedCustomer,
                    actor.userId(),
                    clean.type(),
                    clean.operationKey(),
                    clean.correctionNote(),
                    now);
            Optional<PrivacyRequestRecord> inserted = tryInsertPrivacyRequest(candidate);
            if (inserted.isEmpty()) {
                PrivacyRequestRecord raced = privacyRequestRepository
                        .findByOperationKey(tenantId, clean.operationKey())
                        .orElseThrow(() -> CommerceOsException.of(
                                ApiErrorCode.CONFLICT, "Active privacy request already exists for this type."));
                return resolveIdempotentReplay(raced, lockedCustomer.id(), clean.type(), clean.correctionNote());
            }

            PrivacyRequestRecord saved = inserted.get();
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    "shopper:" + actor.userId(),
                    ActorType.SHOPPER,
                    null,
                    "PRIVACY_REQUEST_SUBMITTED",
                    "privacy_request:" + saved.id(),
                    AuditResult.SUCCESS,
                    CustomerPrivacyPolicy.safePrivacyAuditMeta(saved),
                    now,
                    MDC.get("traceId")));
            recordPrivacyMetric(saved.type(), "submitted");
            return toResponse(saved, false);
        });
    }

    public PrivacyRequestPageResponse listForShopper(
            AuthenticatedActor actor, UUID tenantId, String cursor, Integer limitParam) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        int limit = MerchantCustomerDirectoryService.resolveLimit(limitParam);

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = initializationService.ensureCustomerInCurrentTx(tenantId, actor.userId());
            String fingerprint = "c:" + customer.id();
            DecodedCursor decoded = cursorCodec.decodeAndVerify(cursor, tenantId, SCOPE_SHOPPER, fingerprint);

            List<PrivacyRequestRecord> rows =
                    privacyRequestRepository.listByCustomer(tenantId, customer.id(), decoded, limit + 1);
            return buildPage(rows, tenantId, SCOPE_SHOPPER, fingerprint, limit);
        });
    }

    public PrivacyRequestResponse getForShopper(AuthenticatedActor actor, UUID tenantId, UUID requestId) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        Objects.requireNonNull(requestId, "requestId must not be null");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = initializationService.ensureCustomerInCurrentTx(tenantId, actor.userId());
            PrivacyRequestRecord record = privacyRequestRepository
                    .findByIdAndCustomer(tenantId, customer.id(), requestId)
                    .orElseThrow(() -> CommerceOsException.notFound("Privacy request was not found."));
            return toResponse(record, false);
        });
    }

    public PersonalDataExportResponse exportForShopper(AuthenticatedActor actor, UUID tenantId, UUID requestId) {
        CustomerProfileService.requireVerifiedShopperActor(actor, tenantId);
        Objects.requireNonNull(requestId, "requestId must not be null");
        Instant now = clock.instant();

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            requireActiveOrRestrictedTenantShared(tenantId);
            CustomerRecord customer = initializationService.ensureCustomerInCurrentTx(tenantId, actor.userId());
            if (!customer.isActive()) {
                throw CommerceOsException.forbidden("Customer account is disabled or anonymized.");
            }
            PrivacyRequestRecord request = privacyRequestRepository
                    .findByIdAndCustomer(tenantId, customer.id(), requestId)
                    .orElseThrow(() -> CommerceOsException.notFound("Privacy request was not found."));
            validateExportEligibility(request);

            Optional<ShopperIdentityView> identityOpt = shopperIdentityPort.findShopperById(tenantId, actor.userId());
            boolean verified =
                    identityOpt.map(ShopperIdentityView::emailVerified).orElse(false);

            CustomerProfileResponse profile = CustomerProfileService.toResponse(customer, verified);
            List<CustomerAddressResponse> addresses = addressRepository.listByCustomer(tenantId, customer.id()).stream()
                    .map(CustomerAddressService::toResponse)
                    .toList();
            ExportIdentitySummary identitySummary = identityOpt
                    .map(v -> new ExportIdentitySummary(
                            v.shopperIdentityId(), v.emailVerified(), v.verifiedAt(), v.lastLoginAt()))
                    .orElse(null);
            List<PrivacyRequestResponse> history =
                    privacyRequestRepository.listByCustomerAll(tenantId, customer.id()).stream()
                            .map(r -> toResponse(r, false))
                            .toList();
            Map<String, List<Map<String, Object>>> additionalModuleData = new LinkedHashMap<>();
            for (CustomerPrivacyParticipant participant : privacyParticipants) {
                participant
                        .exportCustomerData(tenantId, customer.id())
                        .ifPresent(section ->
                                additionalModuleData.put(section.moduleName(), List.copyOf(section.records())));
            }

            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    "shopper:" + actor.userId(),
                    ActorType.SHOPPER,
                    null,
                    "PRIVACY_EXPORT_ACCESSED",
                    "privacy_request:" + request.id(),
                    AuditResult.SUCCESS,
                    CustomerPrivacyPolicy.safePrivacyAuditMeta(request),
                    now,
                    MDC.get("traceId")));

            return new PersonalDataExportResponse(
                    request.id(),
                    tenantId,
                    now,
                    CustomerPrivacyPolicy.EXPORT_COVERED_MODULES,
                    CustomerPrivacyPolicy.EXPORT_DEFERRED_MODULES,
                    profile,
                    addresses,
                    identitySummary,
                    history,
                    additionalModuleData);
        });
    }

    public PrivacyRequestPageResponse listForMerchant(
            AuthenticatedActor actor,
            UUID tenantId,
            PrivacyRequestStatus statusFilter,
            String cursor,
            Integer limitParam) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.PRIVACY_MANAGE);
        int limit = MerchantCustomerDirectoryService.resolveLimit(limitParam);
        String fingerprint = "status:" + (statusFilter != null ? statusFilter.name() : "ALL");
        DecodedCursor decoded = cursorCodec.decodeAndVerify(cursor, tenantId, SCOPE_MERCHANT, fingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<PrivacyRequestRecord> rows =
                    privacyRequestRepository.listByTenant(tenantId, statusFilter, decoded, limit + 1);
            return buildPage(rows, tenantId, SCOPE_MERCHANT, fingerprint, limit);
        });
    }

    public PrivacyRequestResponse processForMerchant(
            AuthenticatedActor actor, UUID tenantId, UUID requestId, ProcessPrivacyRequest command) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(requestId, "requestId must not be null");
        Objects.requireNonNull(command, "command must not be null");

        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.PRIVACY_MANAGE);
        String cleanReason = validateDecisionReason(command.action(), command.decisionReason());
        String processorId = "merchant:" + workspace.merchantUserId();

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.PRIVACY_MANAGE);
            return processInCurrentTx(
                    tenantId, requestId, command.action(), processorId, cleanReason, ActorType.MERCHANT_USER);
        });
    }

    /**
     * Authorized platform DPDP continuity processing entry point allowing verified erasure or export
     * fulfillment even when a tenant workspace is {@code SUSPENDED} (while preserving {@code ARCHIVED} checks).
     * Requires an active MFA-enabled {@code PLATFORM} operator session with fresh step-up verification.
     */
    public PrivacyRequestResponse processContinuityPrivacyRequest(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID requestId,
            PrivacyProcessingAction action,
            String decisionReason) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(requestId, "requestId must not be null");
        Objects.requireNonNull(action, "action must not be null");
        PlatformOperatorSummary operator = requireVerifiedPlatformContinuityOperator(actor);
        String cleanReason = validateDecisionReason(action, decisionReason);
        String trustedProcessorId = "platform:" + operator.userId();

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantRecord tenant = tenantDirectory
                    .lockTenantForAuthorization(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tenant workspace was not found."));
            if (tenant.status() == TenantStatus.ARCHIVED) {
                throw CommerceOsException.forbidden("Archived tenant workspace cannot process requests.");
            }
            return processInCurrentTx(
                    tenantId, requestId, action, trustedProcessorId, cleanReason, ActorType.PLATFORM_USER);
        });
    }

    private PlatformOperatorSummary requireVerifiedPlatformContinuityOperator(AuthenticatedActor actor) {
        if (actor == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor.audience() != AuthAudience.PLATFORM) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Platform operator authority is required for continuity access.");
        }
        PlatformOperatorSummary operator = platformIdentityLookup
                .findByUserId(actor.userId())
                .filter(op -> op.active() && op.mfaEnabled())
                .orElseThrow(() ->
                        CommerceOsException.forbidden("Active MFA-enabled platform operator authority is required."));
        stepUpVerifier.requireFreshStepUp(actor, AuthAudience.PLATFORM);
        return operator;
    }

    private PrivacyRequestResponse processInCurrentTx(
            UUID tenantId,
            UUID requestId,
            PrivacyProcessingAction action,
            String processorId,
            String decisionReason,
            ActorType actorType) {
        PrivacyRequestRecord preRead = privacyRequestRepository
                .findById(tenantId, requestId)
                .orElseThrow(() -> CommerceOsException.notFound("Privacy request was not found."));

        // Strictly follow lock hierarchy: customers FOR UPDATE -> customer_addresses -> privacy_requests FOR UPDATE
        CustomerRecord lockedCustomer = customerRepository
                .lockById(tenantId, preRead.customerId())
                .orElseThrow(() -> CommerceOsException.notFound("Customer record was not found."));
        PrivacyRequestRecord lockedRequest = privacyRequestRepository
                .lockById(tenantId, requestId)
                .orElseThrow(() -> CommerceOsException.notFound("Privacy request was not found."));

        if (lockedRequest.status().isTerminal()) {
            return resolveTerminalProcessing(lockedRequest, action);
        }

        Instant now = clock.instant();
        if (action == PrivacyProcessingAction.REJECT) {
            return rejectRequestInTx(tenantId, lockedRequest, decisionReason, processorId, actorType, now);
        }
        return completeRequestInTx(
                tenantId, lockedCustomer, lockedRequest, decisionReason, processorId, actorType, now);
    }

    private PrivacyRequestResponse resolveTerminalProcessing(
            PrivacyRequestRecord lockedRequest, PrivacyProcessingAction requestedAction) {
        boolean matchingOutcome = (requestedAction == PrivacyProcessingAction.COMPLETE
                        && lockedRequest.status() == PrivacyRequestStatus.COMPLETED)
                || (requestedAction == PrivacyProcessingAction.REJECT
                        && lockedRequest.status() == PrivacyRequestStatus.REJECTED);
        if (matchingOutcome) {
            return toResponse(lockedRequest, true);
        }
        throw CommerceOsException.of(
                ApiErrorCode.INVALID_TRANSITION, "Privacy request has already reached a conflicting terminal status.");
    }

    private PrivacyRequestResponse rejectRequestInTx(
            UUID tenantId,
            PrivacyRequestRecord lockedRequest,
            String decisionReason,
            String processorId,
            ActorType actorType,
            Instant now) {
        int updated =
                privacyRequestRepository.markRejected(tenantId, lockedRequest.id(), decisionReason, processorId, now);
        if (updated != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Privacy request could not transition to REJECTED.");
        }
        PrivacyRequestRecord reloaded =
                privacyRequestRepository.findById(tenantId, lockedRequest.id()).orElseThrow();
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                processorId,
                actorType,
                null,
                "PRIVACY_REQUEST_REJECTED",
                "privacy_request:" + reloaded.id(),
                AuditResult.SUCCESS,
                CustomerPrivacyPolicy.safePrivacyAuditMeta(reloaded),
                now,
                MDC.get("traceId")));
        recordPrivacyMetric(reloaded.type(), "rejected");
        return toResponse(reloaded, false);
    }

    private PrivacyRequestResponse completeRequestInTx(
            UUID tenantId,
            CustomerRecord lockedCustomer,
            PrivacyRequestRecord lockedRequest,
            String decisionReason,
            String processorId,
            ActorType actorType,
            Instant now) {
        boolean isDelete = lockedRequest.type() == PrivacyRequestType.DELETE;
        Map<String, Object> propagationSummary = isDelete
                ? executeAnonymizationCascade(tenantId, lockedCustomer, now)
                : buildNonErasureSummary(lockedRequest);
        Instant exportExpiresAt =
                (lockedRequest.type() == PrivacyRequestType.ACCESS || lockedRequest.type() == PrivacyRequestType.EXPORT)
                        ? now.plus(Duration.ofDays(7))
                        : null;

        int updated = privacyRequestRepository.markCompleted(
                tenantId,
                lockedRequest.id(),
                PrivacyDecision.FULFILLED,
                decisionReason,
                processorId,
                null,
                exportExpiresAt,
                propagationSummary,
                isDelete,
                now);
        if (updated != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Privacy request could not transition to COMPLETED.");
        }

        PrivacyRequestRecord reloaded =
                privacyRequestRepository.findById(tenantId, lockedRequest.id()).orElseThrow();
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "CUSTOMER",
                lockedCustomer.id().toString(),
                lockedCustomer.version() + 1L,
                CustomerPrivacyPolicy.EVENT_TYPE_PRIVACY_COMPLETED,
                1,
                Map.of(
                        "requestId", reloaded.id().toString(),
                        "customerId", lockedCustomer.id().toString(),
                        "type", reloaded.type().name(),
                        "decision", PrivacyDecision.FULFILLED.name(),
                        "requesterRefHash", reloaded.requesterRefHash()),
                now,
                null));

        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                processorId,
                actorType,
                null,
                isDelete ? "PRIVACY_ERASURE_COMPLETED" : "PRIVACY_REQUEST_COMPLETED",
                "privacy_request:" + reloaded.id(),
                AuditResult.SUCCESS,
                CustomerPrivacyPolicy.safePrivacyAuditMeta(reloaded),
                now,
                MDC.get("traceId")));
        recordPrivacyMetric(reloaded.type(), "completed");
        return toResponse(reloaded, false);
    }

    private Map<String, Object> executeAnonymizationCascade(UUID tenantId, CustomerRecord customer, Instant now) {
        int addressesDeleted = addressRepository.deleteAllForCustomer(tenantId, customer.id());
        customerRepository.anonymizeCustomer(tenantId, customer.id(), now);
        String scrubSalt = cursorCodec.hmacHex("erased-salt|" + tenantId + "|" + customer.id());
        int requestsScrubbed =
                privacyRequestRepository.scrubPiiAcrossCustomerRequests(tenantId, customer.id(), scrubSalt, now);
        boolean identityAnonymized = customer.shopperIdentityId() != null
                && shopperIdentityPort.anonymizeShopperIdentity(
                        tenantId, customer.shopperIdentityId(), CustomerPrivacyPolicy.ANONYMIZED_DISPLAY_NAME, now);

        List<Map<String, Object>> participantResults = new ArrayList<>();
        for (CustomerPrivacyParticipant participant : privacyParticipants) {
            PropagationOutcome outcome =
                    participant.onCustomerAnonymized(tenantId, customer.id(), customer.shopperIdentityId(), now);
            participantResults.add(Map.of(
                    "participant", outcome.participant(),
                    "status", outcome.status().name(),
                    "detail", outcome.detail() == null ? "" : outcome.detail()));
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("addressesDeleted", addressesDeleted);
        summary.put("customerAnonymized", true);
        summary.put("identityAnonymized", identityAnonymized);
        summary.put("requestsScrubbed", requestsScrubbed);
        summary.put("deferredModules", CustomerPrivacyPolicy.EXPORT_DEFERRED_MODULES);
        summary.put("participants", participantResults);
        return summary;
    }

    private static Map<String, Object> buildNonErasureSummary(PrivacyRequestRecord request) {
        if (request.type() == PrivacyRequestType.ACCESS || request.type() == PrivacyRequestType.EXPORT) {
            return Map.of(
                    "exportFormat", "APPLICATION_JSON_FOUNDATION",
                    "coveredModules", CustomerPrivacyPolicy.EXPORT_COVERED_MODULES,
                    "deferredModules", CustomerPrivacyPolicy.EXPORT_DEFERRED_MODULES);
        }
        return Map.of("correctionWorkflow", "REVIEWED_AND_CLOSED");
    }

    private Optional<PrivacyRequestRecord> tryInsertPrivacyRequest(PrivacyRequestRecord candidate) {
        try {
            return privacyRequestRepository.insertIfAbsentByOperationKey(candidate);
        } catch (DataIntegrityViolationException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "An active privacy request of type " + candidate.type().name() + " already exists.");
        }
    }

    private PrivacyRequestResponse resolveIdempotentReplay(
            PrivacyRequestRecord existing, UUID customerId, PrivacyRequestType type, String correctionNote) {
        if (!existing.customerId().equals(customerId)) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Operation key is bound to another privacy request.");
        }
        String canonicalDetails = correctionNote == null ? "" : correctionNote;
        String expectedHash = CustomerPrivacyPolicy.computeSubmissionRequestHash(
                customerId, type, canonicalDetails, cursorCodec::hmacHex);
        if (!expectedHash.equals(existing.requestHash())) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Operation key was already used with a different privacy request payload.");
        }
        return toResponse(existing, true);
    }

    private static void ensureEligibleForPrivacySubmission(CustomerRecord customer) {
        if (customer.isAnonymized()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Customer profile has already been anonymized.");
        }
        if (!customer.isActive()) {
            throw CommerceOsException.forbidden("Disabled customer profile cannot submit privacy requests.");
        }
    }

    private static void validateExportEligibility(PrivacyRequestRecord request) {
        if (request.type() != PrivacyRequestType.ACCESS && request.type() != PrivacyRequestType.EXPORT) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Export payload is only available for ACCESS or EXPORT requests.");
        }
        if (request.status() == PrivacyRequestStatus.REJECTED || request.status() == PrivacyRequestStatus.REQUESTED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Privacy request status is not eligible for export.");
        }
    }

    private static ValidatedSubmission validateSubmission(SubmitPrivacyRequest request) {
        List<FieldViolation> violations = new ArrayList<>();
        if (request.type() == null) {
            violations.add(new FieldViolation("/type", "Privacy request type is required.", "REQUIRED"));
        }
        String opKey = CustomerInputPolicy.normalizeOperationKey(request.operationKey(), "/operationKey", violations);
        boolean noteRequired = request.type() == PrivacyRequestType.CORRECTION;
        String correctionNote = CustomerInputPolicy.normalizeScalar(
                request.correctionNote(),
                "/correctionNote",
                "Correction note",
                noteRequired ? 3 : 0,
                CustomerInputPolicy.MAX_REASON_LENGTH,
                noteRequired,
                violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid privacy request submission.", violations);
        }
        return new ValidatedSubmission(request.type(), opKey, correctionNote);
    }

    private static String validateDecisionReason(PrivacyProcessingAction action, String rawReason) {
        List<FieldViolation> violations = new ArrayList<>();
        boolean required = action == PrivacyProcessingAction.REJECT;
        String clean = CustomerInputPolicy.normalizeScalar(
                rawReason,
                "/decisionReason",
                "Decision reason",
                required ? 3 : 0,
                CustomerInputPolicy.MAX_REASON_LENGTH,
                required,
                violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid privacy decision reason.", violations);
        }
        return clean;
    }

    private PrivacyRequestRecord buildVerifiedRequest(
            UUID tenantId,
            CustomerRecord customer,
            UUID shopperIdentityId,
            PrivacyRequestType type,
            String operationKey,
            String correctionNote,
            Instant now) {
        Map<String, Object> details = correctionNote == null ? null : Map.of("correctionNote", correctionNote);
        String canonicalDetails = correctionNote == null ? "" : correctionNote;
        return new PrivacyRequestRecord(
                UUID.randomUUID(),
                tenantId,
                customer.id(),
                shopperIdentityId,
                customer.normalizedEmail(),
                CustomerPrivacyPolicy.computeRequesterRefHash(tenantId, customer.id(), cursorCodec::hmacHex),
                type,
                PrivacyRequestStatus.VERIFIED,
                PrivacyVerificationMethod.AUTHENTICATED_SESSION,
                operationKey,
                CustomerPrivacyPolicy.computeSubmissionRequestHash(
                        customer.id(), type, canonicalDetails, cursorCodec::hmacHex),
                details,
                now.plus(PRIVACY_SLA),
                null,
                null,
                null,
                null,
                null,
                null,
                now,
                null,
                null,
                null,
                1L,
                now,
                now);
    }

    private PrivacyRequestPageResponse buildPage(
            List<PrivacyRequestRecord> rows, UUID tenantId, String scope, String fingerprint, int limit) {
        boolean hasMore = rows.size() > limit;
        List<PrivacyRequestRecord> pageRows = hasMore ? rows.subList(0, limit) : rows;
        List<PrivacyRequestResponse> items =
                pageRows.stream().map(r -> toResponse(r, false)).toList();
        String nextCursor = null;
        if (hasMore && !pageRows.isEmpty()) {
            PrivacyRequestRecord last = pageRows.get(pageRows.size() - 1);
            nextCursor = cursorCodec.encode(tenantId, scope, fingerprint, last.createdAt(), last.id());
        }
        return new PrivacyRequestPageResponse(items, nextCursor, hasMore);
    }

    private static PrivacyRequestResponse toResponse(PrivacyRequestRecord r, boolean idempotentReplay) {
        return new PrivacyRequestResponse(
                r.id(),
                r.customerId(),
                r.type(),
                r.status(),
                r.verificationMethod(),
                r.operationKey(),
                r.decision(),
                r.decisionReason(),
                r.processedBy(),
                r.propagationSummary(),
                r.verifiedAt(),
                r.processingStartedAt(),
                r.completedAt(),
                r.rejectedAt(),
                r.version(),
                r.createdAt(),
                r.updatedAt(),
                idempotentReplay);
    }

    private void requireActiveOrRestrictedTenantShared(UUID tenantId) {
        TenantRecord tenant = tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant workspace was not found."));
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant workspace is unavailable for privacy requests.");
        }
    }

    private void recordPrivacyMetric(PrivacyRequestType type, String outcome) {
        if (meterRegistry != null) {
            Counter.builder("commerceos.customers.privacy.requests")
                    .tag("type", type.name())
                    .tag("outcome", outcome)
                    .register(meterRegistry)
                    .increment();
        }
    }

    private record ValidatedSubmission(PrivacyRequestType type, String operationKey, String correctionNote) {}
}
