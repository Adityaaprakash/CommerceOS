package com.commerceos.platformops.application;

import com.commerceos.platformops.internal.billing.PlatformBillingPayloadCodec;
import com.commerceos.platformops.internal.billing.PlatformBillingPayloadCodec.EncodedPayload;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.platformops.internal.billing.PlatformBillingWebhookVerifier;
import com.commerceos.platformops.internal.billing.PlatformWebhookEventJdbcRepository;
import com.commerceos.platformops.internal.billing.PlatformWebhookEventJdbcRepository.InsertOutcome;
import com.commerceos.platformops.internal.billing.PlatformWebhookEventJdbcRepository.PlatformWebhookEventRecord;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Raw-body-authenticated, replay-safe ingestion service for CommerceOS platform SaaS billing
 * webhooks into {@code public.platform_webhook_events}. Never trusts client/JSON tenant IDs,
 * never reads merchant commerce secrets, and isolates conflicting duplicate anomalies safely.
 */
@Service
public class PlatformBillingWebhookService {

    private final PlatformWebhookEventJdbcRepository webhookRepository;
    private final PlatformBillingWebhookVerifier verifier;
    private final PlatformBillingPayloadCodec payloadCodec;
    private final PlatformBillingProperties properties;
    private final ObjectMapper objectMapper;
    private final AuditRecorder auditRecorder;
    private final MeterRegistry meterRegistry;

    public PlatformBillingWebhookService(
            PlatformWebhookEventJdbcRepository webhookRepository,
            PlatformBillingWebhookVerifier verifier,
            PlatformBillingPayloadCodec payloadCodec,
            PlatformBillingProperties properties,
            ObjectMapper objectMapper,
            AuditRecorder auditRecorder,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.webhookRepository = Objects.requireNonNull(webhookRepository, "webhookRepository must not be null");
        this.verifier = Objects.requireNonNull(verifier, "verifier must not be null");
        this.payloadCodec = Objects.requireNonNull(payloadCodec, "payloadCodec must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public record PlatformWebhookAckResponse(
            boolean accepted,
            UUID webhookEventId,
            String providerEventId,
            String eventType,
            String status,
            boolean duplicate,
            boolean conflictAnomalyRecorded) {}

    public record MinimizedBillingPayload(
            String providerEventId,
            String eventType,
            Long eventCreatedAtEpochSeconds,
            String externalSubscriptionId,
            String providerPlanId,
            String providerStatus,
            Long currentStartEpochSeconds,
            Long currentEndEpochSeconds,
            Long chargeAtEpochSeconds,
            Long endedAtEpochSeconds,
            Integer paidCount,
            String providerPaymentId,
            String paymentStatus,
            Long paymentAmountPaise,
            String paymentCurrency) {}

    public PlatformWebhookAckResponse ingestRazorpayWebhook(
            String eventIdHeader, String signatureHeader, byte[] rawBodyBytes) {
        if (!properties.enabled()) {
            incrementCounter("commerceos.billing.webhooks.rejected", "reason", "disabled");
            throw CommerceOsException.of(
                    ApiErrorCode.PROVIDER_UNAVAILABLE, "Platform billing webhook endpoint is not enabled.");
        }
        String cleanEventId = validateEventId(eventIdHeader);
        verifySignatureOrThrow(signatureHeader, rawBodyBytes);

        // Parse JSON strictly AFTER raw-byte HMAC verification succeeds.
        JsonNode root = parseVerifiedJson(rawBodyBytes);
        String eventType = textOrNull(root, "event");
        if (eventType == null || eventType.length() > 64) {
            incrementCounter("commerceos.billing.webhooks.rejected", "reason", "invalid_event_type");
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED, "Webhook event type is missing or invalid.");
        }

        String rawPayloadHash = sha256Hex(rawBodyBytes);
        MinimizedBillingPayload minimized = extractMinimizedPayload(cleanEventId, eventType, root);
        String sanitizedJson = serializeMinimized(minimized);
        Instant dbNow = webhookRepository.dbClockNow();
        UUID rowId = UUID.randomUUID();
        EncodedPayload encoded =
                payloadCodec.encode(rowId, properties.provider(), properties.environment(), sanitizedJson);

        PlatformWebhookEventRecord candidate = new PlatformWebhookEventRecord(
                rowId,
                properties.provider(),
                properties.environment(),
                cleanEventId,
                eventType,
                minimized.externalSubscriptionId(),
                minimized.providerPaymentId(),
                rawPayloadHash,
                encoded.storedPayload(),
                encoded.keyId(),
                "RECEIVED",
                false,
                0,
                0,
                properties.webhook().maxAttempts(),
                dbNow,
                null,
                0L,
                null,
                null,
                null,
                dbNow,
                null,
                null,
                1L,
                dbNow,
                dbNow);

        InsertOutcome outcome = webhookRepository.insertIfAbsent(candidate);
        if (outcome.inserted()) {
            incrementCounter("commerceos.billing.webhooks.received", "outcome", "accepted");
            return new PlatformWebhookAckResponse(
                    true,
                    outcome.event().id(),
                    outcome.event().providerEventId(),
                    outcome.event().eventType(),
                    outcome.event().status(),
                    false,
                    false);
        }
        return handleDuplicate(outcome.event(), rawPayloadHash, cleanEventId, eventType, dbNow);
    }

    private PlatformWebhookAckResponse handleDuplicate(
            PlatformWebhookEventRecord existing, String incomingHash, String eventId, String eventType, Instant dbNow) {
        if (existing.payloadHash().equalsIgnoreCase(incomingHash)) {
            incrementCounter("commerceos.billing.webhooks.received", "outcome", "duplicate");
            return new PlatformWebhookAckResponse(
                    true,
                    existing.id(),
                    existing.providerEventId(),
                    existing.eventType(),
                    existing.status(),
                    true,
                    false);
        }
        webhookRepository.recordConflictAnomaly(
                existing.id(), "Conflicting raw payload hash received for duplicate provider event id.", dbNow);
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                "platform-billing-webhook",
                ActorType.WEBHOOK,
                "PLATFORM_BILLING_WEBHOOK_CONFLICT",
                "platform_webhook_events/" + existing.id(),
                existing.resolvedTenantId(),
                AuditResult.FAILURE,
                Map.of(
                        "providerEventId", eventId,
                        "eventType", eventType,
                        "environment", properties.environment()),
                dbNow,
                MDC.get("correlationId")));
        incrementCounter("commerceos.billing.webhooks.received", "outcome", "conflict");
        return new PlatformWebhookAckResponse(
                true, existing.id(), existing.providerEventId(), existing.eventType(), existing.status(), true, true);
    }

    private void verifySignatureOrThrow(String signatureHeader, byte[] rawBodyBytes) {
        var rzp = properties.razorpay();
        if (!verifier.verifyWithRotation(
                rzp.webhookSecret(), rzp.previousWebhookSecret(), rawBodyBytes, signatureHeader)) {
            auditRecorder.recordPlatform(new PlatformAuditEntry(
                    "platform-billing-webhook",
                    ActorType.WEBHOOK,
                    "PLATFORM_BILLING_WEBHOOK_SIGNATURE_REJECTED",
                    "platform_webhook_events",
                    null,
                    AuditResult.FAILURE,
                    Map.of("environment", properties.environment()),
                    webhookRepository.dbClockNow(),
                    MDC.get("correlationId")));
            incrementCounter("commerceos.billing.webhooks.rejected", "reason", "signature_mismatch");
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Platform billing webhook signature verification failed.");
        }
    }

    private String validateEventId(String eventIdHeader) {
        if (eventIdHeader == null) {
            incrementCounter("commerceos.billing.webhooks.rejected", "reason", "missing_event_id");
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "X-Razorpay-Event-Id header is required.");
        }
        String clean = eventIdHeader.trim();
        if (clean.isEmpty() || clean.length() > 128) {
            incrementCounter("commerceos.billing.webhooks.rejected", "reason", "invalid_event_id");
            throw CommerceOsException.of(
                    ApiErrorCode.VALIDATION_FAILED, "X-Razorpay-Event-Id header must be 1..128 characters.");
        }
        return clean;
    }

    private JsonNode parseVerifiedJson(byte[] rawBodyBytes) {
        try {
            JsonNode root = objectMapper.readTree(rawBodyBytes);
            if (root == null || !root.isObject()) {
                throw CommerceOsException.of(
                        ApiErrorCode.PAYMENT_VERIFICATION_FAILED, "Webhook payload must be a JSON object.");
            }
            return root;
        } catch (CommerceOsException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            incrementCounter("commerceos.billing.webhooks.rejected", "reason", "invalid_json");
            throw CommerceOsException.of(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED, "Webhook JSON payload could not be parsed.");
        }
    }

    private static MinimizedBillingPayload extractMinimizedPayload(String eventId, String eventType, JsonNode root) {
        JsonNode sub = root.path("payload").path("subscription").path("entity");
        JsonNode pay = root.path("payload").path("payment").path("entity");
        // Strictly ignore any client/forged notes (e.g. notes.tenantId); tenant routing is DB-authoritative only.
        return new MinimizedBillingPayload(
                eventId,
                eventType,
                longOrNull(root, "created_at"),
                textOrNull(sub, "id"),
                textOrNull(sub, "plan_id"),
                textOrNull(sub, "status"),
                longOrNull(sub, "current_start"),
                longOrNull(sub, "current_end"),
                longOrNull(sub, "charge_at"),
                longOrNull(sub, "ended_at"),
                intOrNull(sub, "paid_count"),
                textOrNull(pay, "id"),
                textOrNull(pay, "status"),
                longOrNull(pay, "amount"),
                textOrNull(pay, "currency"));
    }

    private String serializeMinimized(MinimizedBillingPayload payload) {
        Map<String, Object> safe = new LinkedHashMap<>();
        safe.put("providerEventId", payload.providerEventId());
        safe.put("eventType", payload.eventType());
        safe.put("eventCreatedAtEpochSeconds", payload.eventCreatedAtEpochSeconds());
        safe.put("externalSubscriptionId", payload.externalSubscriptionId());
        safe.put("providerPlanId", payload.providerPlanId());
        safe.put("providerStatus", payload.providerStatus());
        safe.put("currentStartEpochSeconds", payload.currentStartEpochSeconds());
        safe.put("currentEndEpochSeconds", payload.currentEndEpochSeconds());
        safe.put("chargeAtEpochSeconds", payload.chargeAtEpochSeconds());
        safe.put("endedAtEpochSeconds", payload.endedAtEpochSeconds());
        safe.put("paidCount", payload.paidCount());
        safe.put("providerPaymentId", payload.providerPaymentId());
        safe.put("paymentStatus", payload.paymentStatus());
        safe.put("paymentAmountPaise", payload.paymentAmountPaise());
        safe.put("paymentCurrency", payload.paymentCurrency());
        return objectMapper.writeValueAsString(safe);
    }

    private void incrementCounter(String name, String tagKey, String tagValue) {
        if (meterRegistry != null) {
            meterRegistry.counter(name, tagKey, tagValue).increment();
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        JsonNode value = node.path(field);
        return value.isString() && !value.asString().isBlank()
                ? value.asString().trim()
                : null;
    }

    private static Long longOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        JsonNode value = node.path(field);
        return value.isNumber() && value.asLong(0L) > 0L ? value.asLong() : null;
    }

    private static Integer intOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asInt() : null;
    }
}
