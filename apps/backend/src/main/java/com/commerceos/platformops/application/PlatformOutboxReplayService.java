package com.commerceos.platformops.application;

import com.commerceos.identity.application.PlatformIdentityLookupService;
import com.commerceos.identity.application.PlatformIdentityLookupService.PlatformOperatorSummary;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.LinkedNotificationSummary;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.OutboxReplayHistoryEntry;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.PlatformOutboxDetailResponse;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.PlatformOutboxListResponse;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.PlatformOutboxSummary;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.ReplayOutboxRequest;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.ReplayOutboxResponse;
import com.commerceos.platformops.internal.notification.NotificationLogRecord;
import com.commerceos.platformops.internal.outbox.OutboxReplayEligibilityPolicy;
import com.commerceos.platformops.internal.outbox.OutboxReplayEligibilityPolicy.LockedOutboxEvent;
import com.commerceos.platformops.internal.outbox.PlatformOutboxReplayRepository;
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
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Platform operations service authorizing dead-letter queue inspection and atomic replay
 * scheduling under platform MFA/step-up, tenant {@code FORCE RLS}, and dual audit recording.
 */
@Service
public class PlatformOutboxReplayService {

    private static final int DEFAULT_ADDITIONAL_ATTEMPTS = 3;
    private static final Set<String> VALID_STATES =
            Set.of("PENDING", "PROCESSING", "FAILED", "PUBLISHED", "DEAD_LETTER");
    private static final Set<String> VALID_CONSUMERS = Set.of("NOTIFICATION", "ALL");

    private final PlatformIdentityLookupService platformIdentityLookup;
    private final StepUpVerifier stepUpVerifier;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PlatformOutboxReplayRepository replayRepository;
    private final OutboxReplayEligibilityPolicy eligibilityPolicy;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public PlatformOutboxReplayService(
            PlatformIdentityLookupService platformIdentityLookup,
            StepUpVerifier stepUpVerifier,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            PlatformOutboxReplayRepository replayRepository,
            OutboxReplayEligibilityPolicy eligibilityPolicy,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.platformIdentityLookup =
                Objects.requireNonNull(platformIdentityLookup, "platformIdentityLookup must not be null");
        this.stepUpVerifier = Objects.requireNonNull(stepUpVerifier, "stepUpVerifier must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.replayRepository = Objects.requireNonNull(replayRepository, "replayRepository must not be null");
        this.eligibilityPolicy = Objects.requireNonNull(eligibilityPolicy, "eligibilityPolicy must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public PlatformOutboxListResponse listOutboxOperations(
            AuthenticatedActor actor, String state, UUID tenantId, Integer limit) {
        requirePlatformSession(actor);
        String cleanState = normalizeOptionalState(state);
        int boundedLimit = limit == null ? 50 : Math.min(100, Math.max(1, limit));
        return new PlatformOutboxListResponse(
                replayRepository.listPlatformOutboxOperations(cleanState, tenantId, boundedLimit));
    }

    public PlatformOutboxDetailResponse inspectOutboxOperation(AuthenticatedActor actor, UUID outboxId) {
        Objects.requireNonNull(outboxId, "outboxId must not be null");
        requirePlatformSession(actor);
        PlatformOutboxSummary target = replayRepository
                .resolveOutboxTarget(outboxId)
                .orElseThrow(() -> CommerceOsException.notFound("Outbox event was not found."));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(target.tenantId(), () -> {
            LockedOutboxEvent locked = replayRepository
                    .findOutboxEventReadOnly(target.tenantId(), outboxId)
                    .orElseThrow(() -> CommerceOsException.notFound("Outbox event was not found."));
            LinkedNotificationSummary notification = replayRepository
                    .findLinkedNotificationReadOnly(target.tenantId(), outboxId, locked.eventId())
                    .map(PlatformOutboxReplayService::toLinkedNotification)
                    .orElse(null);
            List<OutboxReplayHistoryEntry> history = replayRepository.findReplayHistory(target.tenantId(), outboxId);
            return new PlatformOutboxDetailResponse(target, locked.lastErrorSummary(), notification, history);
        });
    }

    public ReplayOutboxResponse scheduleReplay(AuthenticatedActor actor, UUID outboxId, ReplayOutboxRequest request) {
        Objects.requireNonNull(outboxId, "outboxId must not be null");
        if (request == null) {
            throw CommerceOsException.validationFailed("Replay request body is required.", List.of());
        }
        PlatformOperatorSummary operator = requirePlatformStepUp(actor);
        String cleanReason = normalizeRequiredReason(request.reason());
        String cleanTicket = normalizeOptionalTicket(request.ticketRef());
        String targetConsumer = normalizeTargetConsumer(request.targetConsumer());
        int additionalAttempts =
                request.additionalAttempts() == null ? DEFAULT_ADDITIONAL_ATTEMPTS : request.additionalAttempts();

        PlatformOutboxSummary target = replayRepository
                .resolveOutboxTarget(outboxId)
                .orElseThrow(() -> CommerceOsException.notFound("Outbox event was not found."));
        UUID tenantId = target.tenantId();
        Instant now = clock.instant();
        String traceId = MDC.get("traceId");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantRecord tenant = tenantDirectory
                    .lockTenantById(tenantId)
                    .orElseThrow(() -> CommerceOsException.notFound("Target tenant was not found."));
            LockedOutboxEvent outbox = replayRepository
                    .lockOutboxEventForUpdate(tenantId, outboxId)
                    .orElseThrow(() -> CommerceOsException.notFound("Outbox event was not found."));
            NotificationLogRecord notification = replayRepository
                    .lockLinkedNotificationForUpdate(tenantId, outboxId, outbox.eventId())
                    .orElse(null);

            eligibilityPolicy.validateEligible(tenant.status(), outbox, notification, targetConsumer);

            int updatedOutbox = replayRepository.scheduleOutboxReplay(
                    tenantId,
                    outboxId,
                    outbox.attempts() + additionalAttempts,
                    targetConsumer,
                    operator.userId().toString(),
                    cleanReason,
                    now);
            if (updatedOutbox != 1) {
                throw CommerceOsException.conflict("Outbox event state changed concurrently; replay aborted.");
            }

            UUID notificationId = null;
            if (notification != null) {
                int updatedNotif = replayRepository.scheduleNotificationReplay(
                        tenantId, notification.id(), notification.attemptCount() + additionalAttempts, now);
                if (updatedNotif != 1) {
                    throw CommerceOsException.conflict(
                            "Linked notification state changed concurrently; replay aborted.");
                }
                notificationId = notification.id();
            }

            UUID historyId = replayRepository.insertReplayHistory(
                    tenantId,
                    outboxId,
                    notificationId,
                    targetConsumer,
                    operator.userId().toString(),
                    cleanReason,
                    cleanTicket,
                    outbox,
                    traceId,
                    now);

            recordDualReplayAudit(
                    operator.userId(),
                    tenantId,
                    outbox,
                    notificationId,
                    historyId,
                    targetConsumer,
                    cleanTicket,
                    now,
                    traceId);

            return new ReplayOutboxResponse(
                    outboxId,
                    tenantId,
                    outbox.eventId(),
                    outbox.eventType(),
                    outbox.state(),
                    "PENDING",
                    targetConsumer,
                    outbox.replayCount() + 1,
                    notificationId,
                    historyId,
                    now);
        });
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

    private void recordDualReplayAudit(
            UUID actorUserId,
            UUID tenantId,
            LockedOutboxEvent outbox,
            UUID notificationId,
            UUID historyId,
            String targetConsumer,
            String ticketRef,
            Instant occurredAt,
            String traceId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("outboxId", outbox.id().toString());
        metadata.put("eventId", outbox.eventId().toString());
        metadata.put("eventType", outbox.eventType());
        metadata.put("priorState", outbox.state());
        metadata.put("scheduledState", "PENDING");
        metadata.put("targetConsumer", targetConsumer);
        metadata.put("replayCount", outbox.replayCount() + 1);
        metadata.put("historyId", historyId.toString());
        if (notificationId != null) {
            metadata.put("notificationId", notificationId.toString());
        }
        if (ticketRef != null) {
            metadata.put("ticketRef", ticketRef);
        }

        String actorId = actorUserId.toString();
        String resource = "outbox_event:" + outbox.id();
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                actorId,
                ActorType.PLATFORM_USER,
                "OUTBOX_REPLAY_SCHEDULED",
                resource,
                tenantId,
                AuditResult.SUCCESS,
                metadata,
                occurredAt,
                traceId));
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                ActorType.PLATFORM_USER,
                null,
                "OUTBOX_REPLAY_SCHEDULED",
                resource,
                AuditResult.SUCCESS,
                metadata,
                occurredAt,
                traceId));
    }

    private static LinkedNotificationSummary toLinkedNotification(NotificationLogRecord r) {
        return new LinkedNotificationSummary(
                r.id(),
                r.templateKey(),
                r.templateVersion(),
                r.status().name(),
                r.outcomeCertainty().name(),
                r.attemptCount(),
                r.maxAttempts(),
                r.lastErrorCode(),
                r.acceptedAt(),
                r.deadLetteredAt());
    }

    private static String normalizeOptionalState(String state) {
        if (state == null || state.isBlank()) {
            return null;
        }
        String normalized = state.trim().toUpperCase(Locale.ROOT);
        if (!VALID_STATES.contains(normalized)) {
            throw CommerceOsException.validationFailed(
                    "Invalid outbox state filter.",
                    List.of(new FieldViolation("/state", "Unsupported outbox state", "INVALID_STATE")));
        }
        return normalized;
    }

    private static String normalizeTargetConsumer(String rawConsumer) {
        if (rawConsumer == null || rawConsumer.isBlank()) {
            return "NOTIFICATION";
        }
        String normalized = rawConsumer.trim().toUpperCase(Locale.ROOT);
        if (!VALID_CONSUMERS.contains(normalized)) {
            throw CommerceOsException.validationFailed(
                    "Invalid targetConsumer.",
                    List.of(new FieldViolation("/targetConsumer", "Must be NOTIFICATION or ALL", "INVALID_CONSUMER")));
        }
        return normalized;
    }

    private static String normalizeRequiredReason(String raw) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "reason is required.", List.of(new FieldViolation("/reason", "reason is required", "REQUIRED")));
        }
        String trimmed = raw.trim();
        if (trimmed.length() < 5 || trimmed.length() > 500) {
            throw CommerceOsException.validationFailed(
                    "reason length must be between 5 and 500 characters.",
                    List.of(new FieldViolation("/reason", "Invalid reason length", "INVALID_LENGTH")));
        }
        return trimmed;
    }

    private static String normalizeOptionalTicket(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() < 2 || trimmed.length() > 64) {
            throw CommerceOsException.validationFailed(
                    "ticketRef length must be between 2 and 64 characters.",
                    List.of(new FieldViolation("/ticketRef", "Invalid ticketRef length", "INVALID_LENGTH")));
        }
        return trimmed;
    }
}
