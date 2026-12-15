package com.commerceos.platformops.internal.notification;

import com.commerceos.platformops.internal.notification.NotificationLogJdbcRepository.RegisterResult;
import com.commerceos.platformops.internal.notification.TransactionalNotificationComposer.ComposedNotification;
import com.commerceos.platformops.internal.notification.TransactionalNotificationComposer.CompositionOutcome;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.notification.EmailDeliveryException;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailFailureClassification;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * Orchestrates lock-free notification delivery with database-backed logical deduplication,
 * fenced claims, in-flight ambiguity protection, bounded exponential backoff, and crash recovery.
 */
@Service
public class NotificationDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(NotificationDeliveryService.class);
    private static final String WORKER_OWNER_ID = "notification-worker-" + UUID.randomUUID();
    private static final String DEV_NOOP_PROVIDER = "logging-dev-noop";

    private final TransactionalNotificationComposer composer;
    private final NotificationLogJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ObjectProvider<EmailProviderPort> emailProvider;
    private final NotificationRetryPolicy retryPolicy;
    private final NotificationMetrics metrics;
    private final Environment environment;
    private final Clock clock;

    public NotificationDeliveryService(
            TransactionalNotificationComposer composer,
            NotificationLogJdbcRepository repository,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<EmailProviderPort> emailProvider,
            NotificationRetryPolicy retryPolicy,
            NotificationMetrics metrics,
            Environment environment,
            Clock clock) {
        this.composer = Objects.requireNonNull(composer, "composer must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.emailProvider = Objects.requireNonNull(emailProvider, "emailProvider must not be null");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public void processOutboxClaim(OutboxClaim claim) {
        Objects.requireNonNull(claim, "claim must not be null");
        Optional<ComposedNotification> composedOpt = composer.composeFromClaim(claim);
        if (composedOpt.isEmpty()) {
            throw new OutboxHandlingException(
                    "NO_OUTBOX_HANDLER", "No notification mapping for event type " + claim.eventType(), false);
        }
        ComposedNotification composed = composedOpt.get();
        if (composed.outcome() == CompositionOutcome.SUPPRESS_INTERNAL) {
            return;
        }
        if (composed.outcome() == CompositionOutcome.SKIP) {
            recordSkippedNotification(claim, composed);
            metrics.recordSkipped(composed.skipReasonCode());
            return;
        }

        UUID tenantId = claim.tenantId();
        Instant now = clock.instant();
        NotificationLogRecord record = registerLogicalNotification(claim, composed, now);
        if (record.status().isTerminalNoResend()) {
            metrics.recordDeduplicated(composed.templateKey());
            return;
        }
        if (record.status() == NotificationStatus.DEAD_LETTER) {
            throw new OutboxHandlingException(
                    "NOTIFICATION_DEAD_LETTERED",
                    "Notification is in dead-letter state pending operator replay.",
                    true);
        }

        if (requiresAmbiguityReconciliation(record, now)) {
            handleAmbiguousOrStaleInFlight(tenantId, record, now);
            return;
        }

        NotificationLogRecord claimed = acquireExecutableClaim(tenantId, record, now);
        dispatchOutsideTransaction(tenantId, claim, composed, claimed);
    }

    private NotificationLogRecord registerLogicalNotification(
            OutboxClaim claim, ComposedNotification composed, Instant now) {
        UUID tenantId = claim.tenantId();
        int maxAttempts = Math.max(1, Math.min(claim.maxAttempts(), retryPolicy.defaultMaxAttempts()));
        RegisterResult reg = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> repository.registerOrFindExisting(
                        tenantId,
                        claim.eventId(),
                        claim.id(),
                        claim.eventType(),
                        claim.schemaVersion(),
                        composed.templateKey(),
                        composed.templateVersion(),
                        composed.dedupKey(),
                        composed.recipientIdentity().recipientRef(),
                        composed.recipientIdentity().maskedHint(),
                        maxAttempts,
                        composed.fromAddress(),
                        composed.replyToDomain(),
                        claim.aggregateId(),
                        now));
        return reg.record();
    }

    private void recordSkippedNotification(OutboxClaim claim, ComposedNotification composed) {
        UUID tenantId = claim.tenantId();
        Instant now = clock.instant();
        String skipKey = "skip:" + claim.eventType() + ":" + claim.eventId();
        String recipientRef = "skipped:" + claim.aggregateId();
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            RegisterResult reg = repository.registerOrFindExisting(
                    tenantId,
                    claim.eventId(),
                    claim.id(),
                    claim.eventType(),
                    claim.schemaVersion(),
                    "suppressed.skip",
                    1,
                    skipKey,
                    recipientRef,
                    null,
                    1,
                    composed.fromAddress(),
                    composed.replyToDomain(),
                    claim.aggregateId(),
                    now);
            NotificationLogRecord rec = reg.record();
            if (!rec.status().isTerminalNoResend()) {
                repository
                        .tryAcquireClaim(tenantId, rec.id(), WORKER_OWNER_ID, now, now.plusSeconds(30))
                        .ifPresent(claimed -> repository.markSkipped(
                                tenantId,
                                claimed.id(),
                                claimed.claimToken(),
                                composed.skipReasonCode(),
                                "Notification skipped safely (" + composed.skipReasonCode() + ")",
                                now));
            }
            return null;
        });
    }

    private NotificationLogRecord acquireExecutableClaim(UUID tenantId, NotificationLogRecord record, Instant now) {
        Instant leaseUntil = now.plus(retryPolicy.leaseDuration());
        Optional<NotificationLogRecord> claimedOpt = tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> repository.tryAcquireClaim(tenantId, record.id(), WORKER_OWNER_ID, now, leaseUntil));
        if (claimedOpt.isPresent()) {
            return claimedOpt.get();
        }
        NotificationLogRecord refreshed = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> repository.findById(tenantId, record.id()).orElse(record));
        if (refreshed.status().isTerminalNoResend()) {
            metrics.recordDeduplicated(refreshed.templateKey());
            return null;
        }
        if (refreshed.attemptCount() >= refreshed.maxAttempts()) {
            throw new OutboxHandlingException(
                    "NOTIFICATION_ATTEMPTS_EXHAUSTED", "Notification retry attempts exhausted.", true);
        }
        Duration remainingDelay = computeRemainingBackoff(refreshed.nextAttemptAt(), now);
        throw new OutboxHandlingException(
                "NOTIFICATION_CLAIM_NOT_READY",
                "Notification is currently claimed or waiting for retry backoff.",
                false,
                remainingDelay);
    }

    private void dispatchOutsideTransaction(
            UUID tenantId, OutboxClaim outboxClaim, ComposedNotification composed, NotificationLogRecord claimed) {
        if (claimed == null) {
            return;
        }
        boolean markedInFlight = Boolean.TRUE.equals(tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> repository.markDispatchInFlight(tenantId, claimed.id(), claimed.claimToken(), clock.instant())
                        == 1));
        if (!markedInFlight) {
            metrics.recordStaleClaimRejected();
            throw new OutboxHandlingException(
                    "NOTIFICATION_STALE_CLAIM", "Notification lease lost prior to provider dispatch.", false);
        }

        metrics.recordAttempt(claimed.templateKey());
        Instant sendStart = clock.instant();
        try {
            EmailProviderPort provider = requireConfiguredProvider();
            EmailDispatchRequest request = composer.toDispatchRequest(
                    composed,
                    claimed.providerIdempotencyKey(),
                    outboxClaim.eventId().toString());
            EmailDispatchResult result = provider.send(request);
            finalizeProviderResult(tenantId, claimed, result, Duration.between(sendStart, clock.instant()));
        } catch (EmailDeliveryException ex) {
            finalizeClassifiedFailure(tenantId, claimed, ex);
        } catch (RuntimeException ex) {
            EmailDeliveryException wrapped = new EmailDeliveryException(
                    EmailFailureClassification.RETRYABLE,
                    "PROVIDER_UNEXPECTED_ERROR",
                    SafeMetadataSanitizer.sanitizeSummary(ex.getClass().getSimpleName(), 120));
            finalizeClassifiedFailure(tenantId, claimed, wrapped);
        }
    }

    private void finalizeProviderResult(
            UUID tenantId, NotificationLogRecord claimed, EmailDispatchResult result, Duration latency) {
        Instant now = clock.instant();
        boolean prod = Arrays.asList(environment.getActiveProfiles()).contains("prod");
        if (result != null && result.delivered()) {
            int updated = tenantTxExecutor.executeInTenantTransaction(
                    tenantId,
                    () -> repository.markAccepted(
                            tenantId,
                            claimed.id(),
                            claimed.claimToken(),
                            result.providerName(),
                            result.providerMessageId(),
                            now));
            if (updated == 1) {
                metrics.recordAccepted(claimed.templateKey(), latency);
            } else {
                metrics.recordStaleClaimRejected();
            }
            return;
        }

        if (!prod && result != null && DEV_NOOP_PROVIDER.equals(result.providerName())) {
            int updated = tenantTxExecutor.executeInTenantTransaction(
                    tenantId,
                    () -> repository.markDevNoop(
                            tenantId,
                            claimed.id(),
                            claimed.claimToken(),
                            result.providerName(),
                            result.providerMessageId(),
                            now));
            if (updated == 1) {
                metrics.recordDevNoop(claimed.templateKey());
            } else {
                metrics.recordStaleClaimRejected();
            }
            return;
        }

        throw new EmailDeliveryException(
                EmailFailureClassification.PERMANENT,
                "PROVIDER_DID_NOT_ACCEPT",
                "Transactional email provider did not confirm message acceptance.");
    }

    private void finalizeClassifiedFailure(
            UUID tenantId, NotificationLogRecord claimed, EmailDeliveryException failure) {
        Instant now = clock.instant();
        String safeCode = failure.errorCode();
        String safeSummary = failure.getMessage();

        if (failure.classification() == EmailFailureClassification.AMBIGUOUS) {
            int updated = tenantTxExecutor.executeInTenantTransaction(
                    tenantId,
                    () -> repository.markAmbiguous(
                            tenantId, claimed.id(), claimed.claimToken(), safeCode, safeSummary, now));
            if (updated != 1) {
                metrics.recordStaleClaimRejected();
            } else {
                metrics.recordAmbiguous(claimed.templateKey());
            }
            throw new OutboxHandlingException(safeCode, safeSummary, true);
        }

        boolean exhausted = claimed.attemptCount() >= claimed.maxAttempts();
        boolean terminal = failure.classification() == EmailFailureClassification.PERMANENT || exhausted;
        if (terminal) {
            int updated = tenantTxExecutor.executeInTenantTransaction(
                    tenantId,
                    () -> repository.markDeadLetter(
                            tenantId,
                            claimed.id(),
                            claimed.claimToken(),
                            NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED,
                            safeCode,
                            safeSummary,
                            now));
            if (updated != 1) {
                metrics.recordStaleClaimRejected();
            } else {
                metrics.recordDeadLetter(claimed.templateKey(), safeCode);
            }
            throw new OutboxHandlingException(safeCode, safeSummary, true);
        }

        Duration backoff = retryPolicy.computeBackoff(claimed.attemptCount(), failure.retryAfter());
        Instant nextAttemptAt = now.plus(backoff);
        int updated = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> repository.markRetryPending(
                        tenantId, claimed.id(), claimed.claimToken(), nextAttemptAt, safeCode, safeSummary, now));
        if (updated != 1) {
            metrics.recordStaleClaimRejected();
        } else {
            metrics.recordRetry(claimed.templateKey(), safeCode);
        }
        throw new OutboxHandlingException(safeCode, safeSummary, false, backoff);
    }

    private void handleAmbiguousOrStaleInFlight(UUID tenantId, NotificationLogRecord record, Instant now) {
        Instant leaseUntil = now.plus(retryPolicy.leaseDuration());
        Optional<NotificationLogRecord> claimedOpt = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> repository.reclaimAmbiguousForReconcile(tenantId, record.id(), WORKER_OWNER_ID, now, leaseUntil));
        if (claimedOpt.isEmpty()) {
            throw new OutboxHandlingException(
                    "NOTIFICATION_AMBIGUITY_LOCKED",
                    "Ambiguous notification outcome already under reconciliation.",
                    false);
        }
        NotificationLogRecord claimed = claimedOpt.get();
        EmailProviderPort provider = emailProvider.getIfAvailable();
        Optional<EmailDispatchResult> reconciled = provider == null
                ? Optional.empty()
                : provider.reconcileByIdempotencyKey(claimed.providerIdempotencyKey());
        if (reconciled.isPresent() && reconciled.get().delivered()) {
            EmailDispatchResult result = reconciled.get();
            Instant resolvedAt = clock.instant();
            int updated = tenantTxExecutor.executeInTenantTransaction(
                    tenantId,
                    () -> repository.markAccepted(
                            tenantId,
                            claimed.id(),
                            claimed.claimToken(),
                            result.providerName(),
                            result.providerMessageId(),
                            resolvedAt));
            if (updated == 1) {
                metrics.recordStaleRecovery(true);
            }
            return;
        }

        tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> repository.markAmbiguous(
                        tenantId,
                        claimed.id(),
                        claimed.claimToken(),
                        "AMBIGUOUS_OUTCOME_UNCONFIRMED",
                        "Provider outcome remains ambiguous; blind duplicate send blocked.",
                        clock.instant()));
        metrics.recordStaleRecovery(false);
        log.warn("Blocked duplicate notification resend for ambiguous state id={} tenantId={}", claimed.id(), tenantId);
        throw new OutboxHandlingException(
                "NOTIFICATION_OUTCOME_AMBIGUOUS",
                "Notification outcome ambiguous; duplicate send suppressed pending reconciliation.",
                true);
    }

    private EmailProviderPort requireConfiguredProvider() {
        EmailProviderPort provider = emailProvider.getIfAvailable();
        if (provider == null) {
            throw new EmailDeliveryException(
                    EmailFailureClassification.PERMANENT,
                    "EMAIL_PROVIDER_UNAVAILABLE",
                    "No transactional email provider adapter is configured.");
        }
        return provider;
    }

    private static boolean requiresAmbiguityReconciliation(NotificationLogRecord record, Instant now) {
        if (record.status() == NotificationStatus.AMBIGUOUS) {
            return true;
        }
        return record.status() == NotificationStatus.PROCESSING
                && record.outcomeCertainty() == NotificationOutcomeCertainty.AMBIGUOUS
                && record.leaseUntil() != null
                && !record.leaseUntil().isAfter(now);
    }

    private static Duration computeRemainingBackoff(Instant nextAttemptAt, Instant now) {
        if (nextAttemptAt == null || !nextAttemptAt.isAfter(now)) {
            return null;
        }
        return Duration.between(now, nextAttemptAt);
    }
}
