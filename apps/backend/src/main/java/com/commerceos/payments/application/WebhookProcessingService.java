package com.commerceos.payments.application;

import com.commerceos.payments.application.PaymentCaptureProcessor.CaptureProcessingResult;
import com.commerceos.payments.application.PaymentCaptureProcessor.ProcessPaymentObservationCommand;
import com.commerceos.payments.application.PaymentProviderPort.FetchOrderPaymentsOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.application.PaymentProviderPort.ProviderRefundSummary;
import com.commerceos.payments.application.RefundOutcomeProcessor.OutcomeApplyResult;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentTransactionSource;
import com.commerceos.payments.domain.WebhookEvent;
import com.commerceos.payments.domain.WebhookEvent.SanitizedPayload;
import com.commerceos.payments.domain.WebhookEventStatus;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.persistence.WebhookEventJdbcRepository;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Durable asynchronous webhook processor claiming due {@code public.webhook_events} leases,
 * decrypting minimal event payloads, routing verified capture/authorization/failure facts through
 * {@link PaymentCaptureProcessor}, and enforcing fenced completion or bounded exponential retry.
 */
@Service
public class WebhookProcessingService {

    private static final Logger log = LoggerFactory.getLogger(WebhookProcessingService.class);

    private final TenantTransactionExecutor tenantTxExecutor;
    private final WebhookEventJdbcRepository webhookRepository;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final PaymentEnvelopeCryptoService cryptoService;
    private final PaymentProviderPort providerPort;
    private final PaymentCaptureProcessor captureProcessor;
    private final RefundOutcomeProcessor refundOutcomeProcessor;
    private final PaymentProperties properties;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public WebhookProcessingService(
            TenantTransactionExecutor tenantTxExecutor,
            WebhookEventJdbcRepository webhookRepository,
            PaymentConnectionJdbcRepository connectionRepository,
            PaymentEnvelopeCryptoService cryptoService,
            PaymentProviderPort providerPort,
            PaymentCaptureProcessor captureProcessor,
            RefundOutcomeProcessor refundOutcomeProcessor,
            PaymentProperties properties,
            ObjectMapper objectMapper,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.webhookRepository = Objects.requireNonNull(webhookRepository, "webhookRepository must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
        this.captureProcessor = Objects.requireNonNull(captureProcessor, "captureProcessor must not be null");
        this.refundOutcomeProcessor =
                Objects.requireNonNull(refundOutcomeProcessor, "refundOutcomeProcessor must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public record BatchOutcome(int claimed, int processed, int ignored, int retried, int failed) {}

    public BatchOutcome processDueEventsForTenant(UUID tenantId, String leaseOwner, int batchLimit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(leaseOwner, "leaseOwner must not be null");
        int effectiveLimit = Math.max(1, batchLimit);

        List<WebhookEvent> claimed = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            return webhookRepository.claimDueEvents(
                    tenantId, leaseOwner, dbNow.plus(properties.webhook().staleLeaseDuration()), dbNow, effectiveLimit);
        });

        int processed = 0;
        int ignored = 0;
        int retried = 0;
        int failed = 0;
        for (WebhookEvent event : claimed) {
            SingleEventOutcome outcome = processClaimedEvent(event, leaseOwner);
            switch (outcome) {
                case PROCESSED -> processed++;
                case IGNORED -> ignored++;
                case RETRIED -> retried++;
                case FAILED -> failed++;
                case LEASE_LOST -> {
                    // Stale worker fenced out cleanly.
                }
            }
        }
        return new BatchOutcome(claimed.size(), processed, ignored, retried, failed);
    }

    SingleEventOutcome processClaimedEvent(WebhookEvent event, String expectedLeaseOwner) {
        try {
            SanitizedPayload payload = decryptPayload(event);
            if (event.eventType().startsWith("refund.")) {
                return processRefundWebhookEvent(event, payload, expectedLeaseOwner);
            }
            ResolvedObservation obs = resolveObservation(event, payload);
            if (obs == null) {
                return markTerminalWithFence(
                        event,
                        expectedLeaseOwner,
                        WebhookEventStatus.IGNORED,
                        "Webhook event payload contains no actionable payment entity.");
            }
            CaptureProcessingResult result = captureProcessor.processObservation(new ProcessPaymentObservationCommand(
                    event.tenantId(),
                    event.connectionId(),
                    null,
                    obs.providerOrderId(),
                    obs.providerPaymentId(),
                    obs.paymentStatus(),
                    obs.captured(),
                    obs.amountPaise(),
                    obs.currency(),
                    event.externalAccountId(),
                    event.mode(),
                    true,
                    PaymentTransactionSource.WEBHOOK,
                    event.providerEventId(),
                    payload.safeErrorCode(),
                    payload.safeErrorDescription(),
                    payload.eventCreatedAtEpochSeconds() != null
                            ? Instant.ofEpochSecond(payload.eventCreatedAtEpochSeconds())
                            : event.receivedAt(),
                    ActorType.SYSTEM,
                    "webhook-worker:" + expectedLeaseOwner,
                    event.providerEventId()));

            if (!result.matchedAttempt()) {
                if (event.attempts() < 1) {
                    return scheduleRetryOrFailWithFence(
                            event,
                            expectedLeaseOwner,
                            "No matching payment attempt yet for provider order " + obs.providerOrderId());
                }
                return markTerminalWithFence(
                        event,
                        expectedLeaseOwner,
                        WebhookEventStatus.IGNORED,
                        "No matching payment attempt found for webhook event.");
            }
            return markTerminalWithFence(event, expectedLeaseOwner, WebhookEventStatus.PROCESSED, null);
        } catch (Exception ex) {
            log.warn(
                    "Webhook event processing failed for tenant={} event={} type={}: {}",
                    event.tenantId(),
                    event.id(),
                    event.eventType(),
                    ex.getMessage());
            return scheduleRetryOrFailWithFence(
                    event, expectedLeaseOwner, SafeMetadataSanitizer.sanitizeSummary(ex.getMessage(), 255));
        }
    }

    private SingleEventOutcome processRefundWebhookEvent(
            WebhookEvent event, SanitizedPayload payload, String expectedLeaseOwner) {
        String refundStatus = resolveRefundStatusForEvent(event.eventType(), payload.refundStatus());
        if (payload.providerRefundId() == null || payload.providerPaymentId() == null || refundStatus == null) {
            return markTerminalWithFence(
                    event,
                    expectedLeaseOwner,
                    WebhookEventStatus.IGNORED,
                    "Refund webhook payload omitted required refund or payment identity.");
        }
        ProviderRefundSummary summary = new ProviderRefundSummary(
                payload.providerRefundId(),
                payload.providerPaymentId(),
                payload.amountPaise() != null ? payload.amountPaise() : 0L,
                payload.currency() != null ? payload.currency() : "INR",
                payload.refundReceipt(),
                refundStatus,
                payload.refundSpeedRequested(),
                payload.refundSpeedProcessed(),
                payload.eventCreatedAtEpochSeconds(),
                payload.safeErrorCode(),
                payload.safeErrorDescription());
        OutcomeApplyResult res = refundOutcomeProcessor.processRefundWebhookObservation(
                event.tenantId(),
                event.connectionId(),
                event.mode(),
                event.externalAccountId(),
                summary,
                ActorType.SYSTEM,
                "webhook-worker:" + expectedLeaseOwner,
                event.providerEventId());
        if (!res.matched()) {
            if (event.attempts() < 1) {
                return scheduleRetryOrFailWithFence(
                        event,
                        expectedLeaseOwner,
                        "No matching captured payment transaction yet for refund webhook "
                                + payload.providerPaymentId());
            }
            return markTerminalWithFence(
                    event,
                    expectedLeaseOwner,
                    WebhookEventStatus.IGNORED,
                    "No matching payment transaction found for refund webhook event.");
        }
        return markTerminalWithFence(event, expectedLeaseOwner, WebhookEventStatus.PROCESSED, null);
    }

    private static String resolveRefundStatusForEvent(String eventType, String payloadStatus) {
        if (payloadStatus != null && !payloadStatus.isBlank()) {
            return payloadStatus.trim();
        }
        return switch (eventType) {
            case "refund.processed" -> "processed";
            case "refund.failed" -> "failed";
            case "refund.created", "refund.speed_changed" -> "pending";
            default -> null;
        };
    }

    private ResolvedObservation resolveObservation(WebhookEvent event, SanitizedPayload payload) {
        return switch (event.eventType()) {
            case "payment.captured" -> buildSimpleObservation(payload, "captured", true);
            case "payment.authorized" -> buildSimpleObservation(payload, "authorized", false);
            case "payment.failed" -> buildSimpleObservation(payload, "failed", false);
            case "order.paid" -> resolveOrderPaidObservation(event, payload);
            default -> null;
        };
    }

    private static ResolvedObservation buildSimpleObservation(
            SanitizedPayload payload, String paymentStatus, boolean captured) {
        if (payload.providerOrderId() == null || payload.providerPaymentId() == null) {
            return null;
        }
        return new ResolvedObservation(
                payload.providerOrderId(),
                payload.providerPaymentId(),
                paymentStatus,
                captured,
                payload.amountPaise() != null ? payload.amountPaise() : 0L,
                payload.currency());
    }

    private ResolvedObservation resolveOrderPaidObservation(WebhookEvent event, SanitizedPayload payload) {
        String orderId = payload.providerOrderId();
        if (orderId == null) {
            return null;
        }
        if (payload.providerPaymentId() != null && payload.amountPaise() != null) {
            return new ResolvedObservation(
                    orderId, payload.providerPaymentId(), "captured", true, payload.amountPaise(), payload.currency());
        }
        return fetchCapturedOrderPaymentFallback(event, orderId);
    }

    private ResolvedObservation fetchCapturedOrderPaymentFallback(WebhookEvent event, String providerOrderId) {
        PaymentCredentialsPayload creds = tenantTxExecutor.executeInTenantReadOnlyTransaction(event.tenantId(), () -> {
            PaymentConnection conn = connectionRepository
                    .findById(event.tenantId(), event.connectionId())
                    .orElseThrow(() -> new IllegalStateException("Connection missing for webhook"));
            return cryptoService.decryptCredentials(
                    event.tenantId(),
                    conn.id(),
                    conn.credentialVersion(),
                    conn.webhookSecretVersion(),
                    conn.mode(),
                    conn.encryptedCredentials(),
                    conn.encryptedWebhookSecret());
        });
        FetchOrderPaymentsOutcome outcome = providerPort.fetchPaymentsForOrder(event.mode(), creds, providerOrderId);
        if (!(outcome instanceof FetchOrderPaymentsOutcome.Found found)) {
            throw new IllegalStateException("Unable to look up order payments for order.paid webhook");
        }
        Optional<ProviderPaymentSummary> captured = found.payments().stream()
                .filter(p -> p.captured() || "captured".equalsIgnoreCase(p.status()))
                .findFirst();
        if (captured.isEmpty()) {
            throw new IllegalStateException("order.paid webhook arrived before gateway payment list showed capture");
        }
        ProviderPaymentSummary summary = captured.get();
        return new ResolvedObservation(
                providerOrderId,
                summary.providerPaymentId(),
                "captured",
                true,
                summary.amountPaise(),
                summary.currency());
    }

    private SanitizedPayload decryptPayload(WebhookEvent event) {
        try {
            String plaintext = cryptoService.decryptWebhookPayload(
                    event.tenantId(), event.id(), event.mode(), event.encryptedPayload());
            return objectMapper.readValue(plaintext, SanitizedPayload.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to decrypt sanitized webhook payload", ex);
        }
    }

    private SingleEventOutcome markTerminalWithFence(
            WebhookEvent event, String expectedLeaseOwner, WebhookEventStatus targetStatus, String errorSummary) {
        int updated = tenantTxExecutor.executeInTenantTransaction(event.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(event.tenantId());
            return webhookRepository.markCompletedWithLease(
                    event.tenantId(),
                    event.id(),
                    expectedLeaseOwner,
                    event.leaseGeneration(),
                    targetStatus,
                    errorSummary,
                    dbNow);
        });
        if (updated != 1) {
            incrementMetric("lease_lost");
            return SingleEventOutcome.LEASE_LOST;
        }
        incrementMetric(targetStatus.name().toLowerCase());
        return targetStatus == WebhookEventStatus.PROCESSED ? SingleEventOutcome.PROCESSED : SingleEventOutcome.IGNORED;
    }

    private SingleEventOutcome scheduleRetryOrFailWithFence(
            WebhookEvent event, String expectedLeaseOwner, String errorSummary) {
        int nextAttemptCount = event.attempts() + 1;
        boolean terminal = nextAttemptCount >= event.maxAttempts();
        int updated = tenantTxExecutor.executeInTenantTransaction(event.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(event.tenantId());
            Instant nextRetryAt =
                    terminal ? null : dbNow.plusSeconds(Math.min(300L, 1L << Math.min(8, nextAttemptCount)));
            return webhookRepository.scheduleRetryOrTerminalFailureWithLease(
                    event.tenantId(),
                    event.id(),
                    expectedLeaseOwner,
                    event.leaseGeneration(),
                    terminal,
                    nextRetryAt,
                    errorSummary,
                    dbNow);
        });
        if (updated != 1) {
            incrementMetric("lease_lost");
            return SingleEventOutcome.LEASE_LOST;
        }
        incrementMetric(terminal ? "failed" : "retried");
        return terminal ? SingleEventOutcome.FAILED : SingleEventOutcome.RETRIED;
    }

    private void incrementMetric(String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.payments.webhook.processing", "outcome", outcome)
                    .increment();
        }
    }

    enum SingleEventOutcome {
        PROCESSED,
        IGNORED,
        RETRIED,
        FAILED,
        LEASE_LOST
    }

    private record ResolvedObservation(
            String providerOrderId,
            String providerPaymentId,
            String paymentStatus,
            boolean captured,
            long amountPaise,
            String currency) {}
}
