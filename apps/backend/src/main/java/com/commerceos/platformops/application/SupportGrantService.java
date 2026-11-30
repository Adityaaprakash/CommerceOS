package com.commerceos.platformops.application;

import com.commerceos.identity.application.PlatformIdentityLookupService;
import com.commerceos.identity.application.PlatformIdentityLookupService.PlatformOperatorSummary;
import com.commerceos.platformops.application.SupportGrantModels.CreateSupportGrantRequest;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantRecord;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantStatus;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantSummary;
import com.commerceos.platformops.internal.support.SupportGrantRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.StepUpVerifier;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Orchestrates temporary (<= 60m), dual-control (four-eyes) platform support grant lifecycle
 * and dual tenant/platform audit logging.
 */
@Service
public class SupportGrantService {

    private static final int DEFAULT_DURATION_MINUTES = 30;
    private static final int MAX_DURATION_MINUTES = 60;
    private static final int DEFAULT_LIST_LIMIT = 100;

    private final SupportGrantRepository repository;
    private final PlatformIdentityLookupService platformIdentityLookup;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final StepUpVerifier stepUpVerifier;
    private final Clock clock;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate requiresNewTxTemplate;

    public SupportGrantService(
            SupportGrantRepository repository,
            PlatformIdentityLookupService platformIdentityLookup,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            StepUpVerifier stepUpVerifier,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.platformIdentityLookup =
                Objects.requireNonNull(platformIdentityLookup, "platformIdentityLookup must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.stepUpVerifier = Objects.requireNonNull(stepUpVerifier, "stepUpVerifier must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        PlatformTransactionManager txMgr =
                Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.txTemplate = new TransactionTemplate(txMgr);
        this.requiresNewTxTemplate = new TransactionTemplate(txMgr);
        this.requiresNewTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public SupportGrantSummary requestSupportGrant(AuthenticatedActor actor, CreateSupportGrantRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        PlatformOperatorSummary requester = requirePlatformStepUp(actor);

        Set<SupportScope> scopes = SupportScope.parseAndValidateScopes(request.scopes());
        int durationMinutes = validateDurationMinutes(request.durationMinutes());
        String ticketRef = normalizeRequiredText(request.ticketRef(), 2, 64, "/ticketRef", "ticketRef");
        String reason = normalizeRequiredText(request.reason(), 5, 500, "/reason", "reason");
        UUID operatorId = request.operatorId() != null ? request.operatorId() : requester.userId();

        PlatformOperatorSummary operator = platformIdentityLookup
                .findByUserId(operatorId)
                .orElseThrow(() -> CommerceOsException.validationFailed(
                        "Target platform operator was not found.",
                        List.of(new FieldViolation("/operatorId", "Operator not found", "OPERATOR_NOT_FOUND"))));
        if (!operator.active() || !operator.mfaEnabled()) {
            throw CommerceOsException.forbidden("Target platform operator must be active with enrolled MFA.");
        }

        UUID targetTenantId = request.targetTenantId();
        tenantDirectory
                .findTenantById(targetTenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Target tenant was not found."));

        Instant now = clock.instant();
        Instant expiresAt = now.plus(Duration.ofMinutes(durationMinutes));
        UUID grantId = UUID.randomUUID();

        SupportGrantRecord created = txTemplate.execute(status -> {
            repository.insertSupportGrant(
                    grantId,
                    operator.userId(),
                    targetTenantId,
                    ticketRef,
                    reason,
                    scopes,
                    requester.userId(),
                    expiresAt,
                    now);
            tenantTxExecutor.bindCurrentTransactionToTenant(targetTenantId);
            recordDualGrantAudit(
                    requester.userId(),
                    targetTenantId,
                    grantId,
                    "SUPPORT_GRANT_REQUESTED",
                    AuditResult.SUCCESS,
                    Map.of(
                            "operatorId", operator.userId().toString(),
                            "ticketRef", ticketRef,
                            "scopes", SupportScope.toCanonicalSortedNames(scopes),
                            "expiresAt", expiresAt.toString()),
                    now);
            return repository.findById(grantId).orElseThrow();
        });
        return created.toSummary(now);
    }

    public SupportGrantSummary approveSupportGrant(AuthenticatedActor actor, UUID grantId) {
        Objects.requireNonNull(grantId, "grantId must not be null");
        PlatformOperatorSummary approver = requirePlatformStepUp(actor);
        Instant now = clock.instant();

        ApprovalAttempt attempt = txTemplate.execute(status -> {
            SupportGrantRecord grant = repository
                    .lockById(grantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Support grant was not found."));
            if (grant.status() != SupportGrantStatus.PENDING_APPROVAL) {
                throw CommerceOsException.conflict("Only PENDING_APPROVAL support grants may be approved.");
            }
            if (!now.isBefore(grant.expiresAt())) {
                throw CommerceOsException.conflict("Support grant request has expired before approval.");
            }
            if (approver.userId().equals(grant.requestedBy())
                    || approver.userId().equals(grant.operatorId())) {
                return new ApprovalAttempt(grant, true);
            }
            int rows = repository.approveGrant(grantId, approver.userId(), now);
            if (rows != 1) {
                throw CommerceOsException.conflict("Support grant state changed concurrently.");
            }
            tenantTxExecutor.bindCurrentTransactionToTenant(grant.targetTenantId());
            recordDualGrantAudit(
                    approver.userId(),
                    grant.targetTenantId(),
                    grantId,
                    "SUPPORT_GRANT_APPROVED",
                    AuditResult.SUCCESS,
                    Map.of(
                            "operatorId", grant.operatorId().toString(),
                            "requestedBy", grant.requestedBy().toString(),
                            "ticketRef", grant.ticketRef(),
                            "scopes", SupportScope.toCanonicalSortedNames(grant.scopes())),
                    now);
            return new ApprovalAttempt(repository.findById(grantId).orElseThrow(), false);
        });
        if (attempt != null && attempt.selfApprovalDenied()) {
            recordDeniedApprovalOutOfBand(approver.userId(), attempt.grant(), now);
            throw CommerceOsException.forbidden(
                    "Dual-control approval requires a distinct platform administrator; self-approval is forbidden.");
        }
        return Objects.requireNonNull(attempt).grant().toSummary(now);
    }

    private record ApprovalAttempt(SupportGrantRecord grant, boolean selfApprovalDenied) {}

    public SupportGrantSummary revokeSupportGrant(AuthenticatedActor actor, UUID grantId, String rawRevocationReason) {
        Objects.requireNonNull(grantId, "grantId must not be null");
        PlatformOperatorSummary actorSummary = requirePlatformStepUp(actor);
        String revocationReason = (rawRevocationReason == null || rawRevocationReason.isBlank())
                ? null
                : rawRevocationReason
                        .trim()
                        .substring(0, Math.min(255, rawRevocationReason.trim().length()));
        Instant now = clock.instant();

        SupportGrantRecord revoked = txTemplate.execute(status -> {
            SupportGrantRecord grant = repository
                    .lockById(grantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Support grant was not found."));
            if (grant.status() == SupportGrantStatus.REVOKED) {
                throw CommerceOsException.conflict("Support grant is already revoked.");
            }
            int rows = repository.revokeGrant(grantId, actorSummary.userId(), revocationReason, now);
            if (rows != 1) {
                throw CommerceOsException.conflict("Support grant could not be revoked.");
            }
            tenantTxExecutor.bindCurrentTransactionToTenant(grant.targetTenantId());
            recordDualGrantAudit(
                    actorSummary.userId(),
                    grant.targetTenantId(),
                    grantId,
                    "SUPPORT_GRANT_REVOKED",
                    AuditResult.SUCCESS,
                    Map.of(
                            "operatorId", grant.operatorId().toString(),
                            "ticketRef", grant.ticketRef()),
                    now);
            return repository.findById(grantId).orElseThrow();
        });
        return revoked.toSummary(now);
    }

    public SupportGrantSummary inspectGrant(AuthenticatedActor actor, UUID grantId) {
        Objects.requireNonNull(grantId, "grantId must not be null");
        requirePlatformSession(actor);
        SupportGrantRecord grant = repository
                .findById(grantId)
                .orElseThrow(() -> CommerceOsException.notFound("Support grant was not found."));
        return grant.toSummary(clock.instant());
    }

    public List<SupportGrantSummary> listGrants(AuthenticatedActor actor, UUID optionalTargetTenantId) {
        requirePlatformSession(actor);
        Instant now = clock.instant();
        List<SupportGrantRecord> grants = optionalTargetTenantId != null
                ? repository.listByTargetTenant(optionalTargetTenantId, DEFAULT_LIST_LIMIT)
                : repository.listRecent(DEFAULT_LIST_LIMIT);
        return grants.stream().map(g -> g.toSummary(now)).toList();
    }

    private PlatformOperatorSummary requirePlatformSession(AuthenticatedActor actor) {
        if (actor == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor.audience() != AuthAudience.PLATFORM) {
            throw CommerceOsException.of(ApiErrorCode.AUDIENCE_MISMATCH, "Platform administrator session is required.");
        }
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete platform MFA verification first.");
        }
        if (actor.authState() == AuthSessionState.MFA_ENROLL_REQUIRED || !actor.mfaEnabled()) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED, "Enrolled MFA is required for platform operations.");
        }
        PlatformOperatorSummary operator = platformIdentityLookup
                .findByUserId(actor.userId())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Platform account is unavailable."));
        if (!operator.active() || !operator.mfaEnabled()) {
            throw CommerceOsException.forbidden("Active platform account with MFA enabled is required.");
        }
        return operator;
    }

    private PlatformOperatorSummary requirePlatformStepUp(AuthenticatedActor actor) {
        PlatformOperatorSummary operator = requirePlatformSession(actor);
        stepUpVerifier.requireFreshStepUp(actor, AuthAudience.PLATFORM);
        return operator;
    }

    private void recordDeniedApprovalOutOfBand(UUID actorUserId, SupportGrantRecord grant, Instant now) {
        requiresNewTxTemplate.executeWithoutResult(status -> {
            tenantTxExecutor.bindCurrentTransactionToTenant(grant.targetTenantId());
            recordDualGrantAudit(
                    actorUserId,
                    grant.targetTenantId(),
                    grant.id(),
                    "SUPPORT_GRANT_SELF_APPROVAL_DENIED",
                    AuditResult.DENIED,
                    Map.of(
                            "requestedBy", grant.requestedBy().toString(),
                            "operatorId", grant.operatorId().toString()),
                    now);
        });
    }

    private void recordDualGrantAudit(
            UUID actorUserId,
            UUID targetTenantId,
            UUID grantId,
            String action,
            AuditResult result,
            Map<String, Object> metadata,
            Instant occurredAt) {
        String traceId = MDC.get("traceId");
        String actorId = actorUserId.toString();
        String resource = "support_grant:" + grantId;
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                actorId,
                ActorType.PLATFORM_USER,
                action,
                resource,
                targetTenantId,
                result,
                metadata,
                occurredAt,
                traceId));
        auditRecorder.recordTenant(new TenantAuditEntry(
                targetTenantId,
                actorId,
                ActorType.PLATFORM_USER,
                grantId,
                action,
                resource,
                result,
                metadata,
                occurredAt,
                traceId));
    }

    private static int validateDurationMinutes(Integer rawDuration) {
        if (rawDuration == null) {
            return DEFAULT_DURATION_MINUTES;
        }
        if (rawDuration < 1 || rawDuration > MAX_DURATION_MINUTES) {
            throw CommerceOsException.validationFailed(
                    "Support grant duration must be between 1 and 60 minutes.",
                    List.of(new FieldViolation(
                            "/durationMinutes", "Must be between 1 and 60 minutes", "INVALID_DURATION")));
        }
        return rawDuration;
    }

    private static String normalizeRequiredText(String raw, int minLen, int maxLen, String pointer, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.validationFailed(
                    fieldName + " is required.",
                    List.of(new FieldViolation(pointer, fieldName + " is required", "REQUIRED")));
        }
        String trimmed = raw.trim();
        if (trimmed.length() < minLen || trimmed.length() > maxLen) {
            throw CommerceOsException.validationFailed(
                    fieldName + " length must be between " + minLen + " and " + maxLen + ".",
                    List.of(new FieldViolation(pointer, "Invalid length", "INVALID_LENGTH")));
        }
        return trimmed;
    }
}
