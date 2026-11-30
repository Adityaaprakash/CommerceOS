package com.commerceos.platformops.application;

import com.commerceos.identity.application.PlatformIdentityLookupService;
import com.commerceos.identity.application.PlatformIdentityLookupService.PlatformOperatorSummary;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantRecord;
import com.commerceos.platformops.application.SupportGrantModels.SupportGrantStatus;
import com.commerceos.platformops.internal.support.SupportGrantRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.StepUpVerifier;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reusable fail-closed transactional guard for future platform support-assisted operations.
 * Locks the grant row {@code FOR UPDATE}, binds PostgreSQL tenant context, verifies freshness/scope/operator/tenant,
 * executes the scoped callback, and writes correlated {@code platform_audit_logs} + tenant
 * {@code audit_logs(support_grant_id)} records.
 */
@Service
public class SupportGrantGuard {

    private final SupportGrantRepository repository;
    private final PlatformIdentityLookupService platformIdentityLookup;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final StepUpVerifier stepUpVerifier;
    private final Clock clock;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate requiresNewTxTemplate;

    public SupportGrantGuard(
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

    public <T> T executeWithSupportGrant(
            AuthenticatedActor actor,
            UUID grantId,
            UUID targetTenantId,
            SupportScope requiredScope,
            String actionName,
            String resource,
            Supplier<T> action) {
        Objects.requireNonNull(targetTenantId, "targetTenantId must not be null");
        Objects.requireNonNull(requiredScope, "requiredScope must not be null");
        Objects.requireNonNull(action, "action must not be null");

        PlatformOperatorSummary operator = validateOperatorAndStepUp(actor);
        if (grantId == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.SUPPORT_GRANT_INVALID, "An approved temporary support grant is required.");
        }
        boolean tenantExists = tenantDirectory.findTenantById(targetTenantId).isPresent();
        if (!tenantExists) {
            throw CommerceOsException.of(ApiErrorCode.SUPPORT_GRANT_INVALID, "Target tenant does not exist.");
        }

        Instant now = clock.instant();
        GuardOutcome<T> result = txTemplate.execute(status -> {
            SupportGrantRecord grant = repository.lockById(grantId).orElse(null);
            if (grant == null) {
                return new GuardOutcome<>(false, null, null, grantId, "not_found");
            }
            String denialReason = evaluateGrantDenial(grant, operator.userId(), targetTenantId, requiredScope, now);
            if (denialReason != null) {
                UUID tenantScopedGrantId = grant.targetTenantId().equals(targetTenantId) ? grant.id() : null;
                return new GuardOutcome<>(false, null, tenantScopedGrantId, grant.id(), denialReason);
            }

            try (TenantContextHolder.Scope ignored = TenantContextHolder.open(TenantContext.ofId(targetTenantId))) {
                tenantTxExecutor.bindCurrentTransactionToTenant(targetTenantId);
                T outcome = action.get();
                recordSuccessDualAudit(
                        operator.userId(), targetTenantId, grant.id(), requiredScope, actionName, resource, now);
                return new GuardOutcome<>(true, outcome, grant.id(), grant.id(), null);
            }
        });
        if (result == null || !result.authorized()) {
            UUID tenantScopedGrantId = result != null ? result.tenantScopedGrantId() : null;
            UUID attemptedGrantId = result != null ? result.attemptedGrantId() : grantId;
            String reason = result != null ? result.denialReason() : "not_found";
            recordDeniedOutOfBand(
                    operator.userId(),
                    targetTenantId,
                    tenantScopedGrantId,
                    attemptedGrantId,
                    actionName,
                    resource,
                    reason,
                    now);
            String msg = "not_found".equals(reason)
                    ? "Support grant was not found."
                    : "Support grant does not authorize this operation (" + reason + ").";
            throw CommerceOsException.of(ApiErrorCode.SUPPORT_GRANT_INVALID, msg);
        }
        return result.value();
    }

    private record GuardOutcome<T>(
            boolean authorized, T value, UUID tenantScopedGrantId, UUID attemptedGrantId, String denialReason) {}

    private PlatformOperatorSummary validateOperatorAndStepUp(AuthenticatedActor actor) {
        if (actor == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor.audience() != AuthAudience.PLATFORM) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Platform session is required for support grant execution.");
        }
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete platform MFA verification first.");
        }
        if (actor.authState() == AuthSessionState.MFA_ENROLL_REQUIRED || !actor.mfaEnabled()) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED, "MFA enrollment is required for platform operators.");
        }
        PlatformOperatorSummary operator = platformIdentityLookup
                .findByUserId(actor.userId())
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Platform operator unavailable."));
        if (!operator.active() || !operator.mfaEnabled()) {
            throw CommerceOsException.forbidden("Active platform account with MFA enabled is required.");
        }
        stepUpVerifier.requireFreshStepUp(actor, AuthAudience.PLATFORM);
        return operator;
    }

    private static String evaluateGrantDenial(
            SupportGrantRecord grant,
            UUID operatorUserId,
            UUID targetTenantId,
            SupportScope requiredScope,
            Instant now) {
        if (!grant.operatorId().equals(operatorUserId)) {
            return "operator_mismatch";
        }
        if (!grant.targetTenantId().equals(targetTenantId)) {
            return "tenant_mismatch";
        }
        if (grant.status() != SupportGrantStatus.APPROVED) {
            return "status_" + grant.status().name().toLowerCase(java.util.Locale.ROOT);
        }
        if (grant.revokedAt() != null) {
            return "revoked";
        }
        if (!now.isBefore(grant.expiresAt())) {
            return "expired";
        }
        if (!grant.scopes().contains(requiredScope)) {
            return "scope_missing";
        }
        return null;
    }

    private void recordSuccessDualAudit(
            UUID actorUserId,
            UUID targetTenantId,
            UUID grantId,
            SupportScope scope,
            String actionName,
            String resource,
            Instant now) {
        String traceId = MDC.get("traceId");
        String actorId = actorUserId.toString();
        Map<String, Object> meta = Map.of("scope", scope.name(), "grantId", grantId.toString());
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                actorId,
                ActorType.PLATFORM_USER,
                actionName,
                resource,
                targetTenantId,
                AuditResult.SUCCESS,
                meta,
                now,
                traceId));
        auditRecorder.recordTenant(new TenantAuditEntry(
                targetTenantId,
                actorId,
                ActorType.PLATFORM_USER,
                grantId,
                actionName,
                resource,
                AuditResult.SUCCESS,
                meta,
                now,
                traceId));
    }

    private void recordDeniedOutOfBand(
            UUID actorUserId,
            UUID targetTenantId,
            UUID validSameTenantGrantId,
            UUID attemptedGrantId,
            String actionName,
            String resource,
            String reason,
            Instant now) {
        String traceId = MDC.get("traceId");
        String actorId = actorUserId.toString();
        Map<String, Object> meta = Map.of(
                "reason", reason, "attemptedGrantId", attemptedGrantId != null ? attemptedGrantId.toString() : "none");
        requiresNewTxTemplate.executeWithoutResult(status -> {
            auditRecorder.recordPlatform(new PlatformAuditEntry(
                    actorId,
                    ActorType.PLATFORM_USER,
                    actionName + "_DENIED",
                    resource,
                    targetTenantId,
                    AuditResult.DENIED,
                    meta,
                    now,
                    traceId));
            tenantTxExecutor.bindCurrentTransactionToTenant(targetTenantId);
            auditRecorder.recordTenant(new TenantAuditEntry(
                    targetTenantId,
                    actorId,
                    ActorType.PLATFORM_USER,
                    validSameTenantGrantId,
                    actionName + "_DENIED",
                    resource,
                    AuditResult.DENIED,
                    meta,
                    now,
                    traceId));
        });
    }
}
