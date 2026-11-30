package com.commerceos.identity.internal.audit;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Identity security auditing helper writing strict allowlisted metadata via {@link AuditRecorder}.
 * Uses {@code PROPAGATION_REQUIRES_NEW} for failed/denied attempts so rolled-back authentication
 * transactions never drop audit evidence, and never fabricates tenant IDs.
 */
@Service
public class IdentityAuditHelper {

    private static final Logger log = LoggerFactory.getLogger(IdentityAuditHelper.class);

    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate requiresNewTx;
    private final TenantTransactionExecutor tenantTxExecutor;

    public IdentityAuditHelper(
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager,
            TenantTransactionExecutor tenantTxExecutor) {
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void recordInCurrentTx(
            AuthAudience audience,
            UUID tenantId,
            UUID actorId,
            String action,
            String resource,
            AuditResult result,
            Map<String, Object> extraMetadata) {
        writeAudit(audience, tenantId, actorId, action, resource, result, extraMetadata);
    }

    public void recordIndependentFailure(
            AuthAudience audience,
            UUID tenantId,
            UUID actorId,
            String action,
            String resource,
            AuditResult result,
            Map<String, Object> extraMetadata) {
        try {
            if (audience == AuthAudience.SHOPPER && tenantId != null) {
                tenantTxExecutor.executeInNewTenantTransactionWithoutResult(
                        tenantId,
                        () -> writeAudit(audience, tenantId, actorId, action, resource, result, extraMetadata));
            } else {
                requiresNewTx.executeWithoutResult(
                        status -> writeAudit(audience, tenantId, actorId, action, resource, result, extraMetadata));
            }
        } catch (RuntimeException ex) {
            log.warn(
                    "Failed to persist isolated auth failure audit [action={}]: {}",
                    action,
                    ex.getClass().getSimpleName());
        }
    }

    private void writeAudit(
            AuthAudience audience,
            UUID tenantId,
            UUID actorId,
            String action,
            String resource,
            AuditResult result,
            Map<String, Object> extraMetadata) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("audience", audience != null ? audience.name() : "UNKNOWN");
        if (extraMetadata != null) {
            metadata.putAll(extraMetadata);
        }
        String correlationId = MDC.get("traceId");
        String actorIdStr = actorId != null ? actorId.toString() : null;

        if (audience == AuthAudience.SHOPPER && tenantId != null) {
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    actorIdStr,
                    ActorType.SHOPPER,
                    null,
                    action,
                    resource,
                    result,
                    metadata,
                    clock.instant(),
                    correlationId));
            return;
        }

        ActorType platformActorType = resolvePlatformActorType(audience, actorId);
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                actorIdStr,
                platformActorType,
                action,
                resource,
                tenantId,
                result,
                metadata,
                clock.instant(),
                correlationId));
    }

    private static ActorType resolvePlatformActorType(AuthAudience audience, UUID actorId) {
        if (actorId == null || audience == null || audience == AuthAudience.SHOPPER) {
            return ActorType.ANONYMOUS;
        }
        return switch (audience) {
            case MERCHANT -> ActorType.MERCHANT_USER;
            case PLATFORM -> ActorType.PLATFORM_USER;
            case SHOPPER -> ActorType.ANONYMOUS;
        };
    }
}
