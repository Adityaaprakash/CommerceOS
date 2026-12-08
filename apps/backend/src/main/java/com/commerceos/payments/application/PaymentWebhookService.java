package com.commerceos.payments.application;

import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.WebhookEvent;
import com.commerceos.payments.domain.WebhookEvent.SanitizedPayload;
import com.commerceos.payments.domain.WebhookEventStatus;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository.ConnectionRoutingLookup;
import com.commerceos.payments.internal.persistence.WebhookEventJdbcRepository;
import com.commerceos.payments.internal.persistence.WebhookEventJdbcRepository.InsertOutcome;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService.EnvelopeCiphertext;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService.WebhookSecretCandidate;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService.WebhookSecretsBundle;
import com.commerceos.payments.internal.security.PaymentWebhookVerifier;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Durable, raw-body-authenticated, replay-safe Razorpay webhook ingestion service handling
 * pre-tenant routing via {@code connectionRef}, constant-time signature checks with bounded
 * 24-hour secret rotation grace, account/mode checks, encrypted minimal payload persistence,
 * and atomic conflicting-duplicate anomaly tracking.
 */
@Service
public class PaymentWebhookService {

    private static final Pattern CONNECTION_REF_PATTERN = Pattern.compile("^pconn_[A-Za-z0-9_-]{8,56}$");
    private static final Set<String> SUPPORTED_EVENTS = Set.of(
            "payment.authorized",
            "payment.captured",
            "payment.failed",
            "order.paid",
            "refund.created",
            "refund.processed",
            "refund.failed",
            "refund.speed_changed");

    private final PaymentConnectionJdbcRepository connectionRepository;
    private final WebhookEventJdbcRepository webhookRepository;
    private final PaymentEnvelopeCryptoService cryptoService;
    private final PaymentWebhookVerifier verifier;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentProperties properties;
    private final ObjectMapper objectMapper;
    private final AuditRecorder auditRecorder;
    private final MeterRegistry meterRegistry;

    public PaymentWebhookService(
            PaymentConnectionJdbcRepository connectionRepository,
            WebhookEventJdbcRepository webhookRepository,
            PaymentEnvelopeCryptoService cryptoService,
            PaymentWebhookVerifier verifier,
            TenantTransactionExecutor tenantTxExecutor,
            PaymentProperties properties,
            ObjectMapper objectMapper,
            AuditRecorder auditRecorder,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.webhookRepository = Objects.requireNonNull(webhookRepository, "webhookRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.verifier = Objects.requireNonNull(verifier, "verifier must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public record WebhookAckResponse(
            boolean accepted,
            UUID webhookEventId,
            String providerEventId,
            String eventType,
            WebhookEventStatus status,
            boolean duplicate,
            boolean conflictAnomalyRecorded) {}

    public WebhookAckResponse ingestRazorpayWebhook(
            String connectionRef, String eventIdHeader, String signatureHeader, byte[] rawBodyBytes) {
        String cleanEventId = validateRequiredEventId(eventIdHeader);
        if (!verifier.isValidSignatureFormat(signatureHeader)) {
            incrementMetric("rejected", "invalid_signature_format");
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Missing or malformed Razorpay webhook signature header.");
        }
        if (connectionRef == null
                || !CONNECTION_REF_PATTERN.matcher(connectionRef.trim()).matches()) {
            incrementMetric("rejected", "invalid_connection_ref");
            throw CommerceOsException.notFound("Payment webhook connection was not found.");
        }
        String cleanRef = connectionRef.trim();
        ConnectionRoutingLookup routing = connectionRepository
                .resolveRoutingByConnectionRef(cleanRef)
                .orElseThrow(() -> {
                    incrementMetric("rejected", "unknown_connection");
                    return CommerceOsException.notFound("Payment webhook connection was not found.");
                });

        if ("SUSPENDED".equals(routing.tenantStatus()) || "ARCHIVED".equals(routing.tenantStatus())) {
            incrementMetric("rejected", "tenant_inactive");
            throw CommerceOsException.of(
                    ApiErrorCode.TENANT_SUSPENDED, "Workspace tenant cannot accept webhook deliveries.");
        }
        if (routing.provider() != PaymentProvider.RAZORPAY) {
            throw CommerceOsException.of(ApiErrorCode.PAYMENT_CONFIGURATION_INVALID, "Unsupported webhook provider.");
        }

        String rawPayloadHash = sha256Hex(rawBodyBytes);
        IngestOutcome outcome = tenantTxExecutor.executeInTenantTransaction(
                routing.tenantId(),
                () -> verifyAndPersistInTx(
                        routing, cleanEventId, signatureHeader.trim(), rawBodyBytes, rawPayloadHash));

        if (outcome.rejectedCode() != null) {
            throw CommerceOsException.of(outcome.rejectedCode(), outcome.rejectedMessage());
        }
        return outcome.ack();
    }

    private IngestOutcome verifyAndPersistInTx(
            ConnectionRoutingLookup routing,
            String providerEventId,
            String signatureHex,
            byte[] rawBodyBytes,
            String payloadHash) {
        UUID tenantId = routing.tenantId();
        PaymentConnection conn = connectionRepository
                .findById(tenantId, routing.connectionId())
                .orElseThrow(() -> CommerceOsException.notFound("Payment connection was not found."));
        Instant dbNow = connectionRepository.dbClockNow(tenantId);

        WebhookSecretsBundle secrets = cryptoService.decryptWebhookSecrets(
                tenantId,
                conn.id(),
                conn.mode(),
                conn.encryptedWebhookSecret(),
                conn.webhookSecretVersion(),
                conn.previousEncryptedWebhookSecret(),
                conn.previousWebhookSecretVersion());

        Long verifiedSecretVersion = verifyAgainstAllowedSecrets(conn, secrets, rawBodyBytes, signatureHex, dbNow);
        if (verifiedSecretVersion == null) {
            recordSafeAudit(
                    tenantId, conn, providerEventId, "PAYMENT_WEBHOOK_SIGNATURE_REJECTED", AuditResult.FAILURE, dbNow);
            incrementMetric("rejected", "signature_mismatch");
            return IngestOutcome.rejected(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Razorpay webhook signature verification failed.");
        }

        // Only parse JSON strictly AFTER cryptographic raw-body signature verification succeeds.
        JsonNode root = parseVerifiedJson(rawBodyBytes);
        String accountId = textOrNull(root, "account_id");
        if (accountId == null || !conn.externalAccountId().equals(accountId)) {
            recordSafeAudit(
                    tenantId, conn, providerEventId, "PAYMENT_WEBHOOK_ACCOUNT_MISMATCH", AuditResult.FAILURE, dbNow);
            incrementMetric("rejected", "account_mismatch");
            return IngestOutcome.rejected(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED,
                    "Webhook account_id does not match connected merchant account.");
        }

        String eventType = textOrNull(root, "event");
        if (eventType == null || eventType.length() > 64) {
            recordSafeAudit(
                    tenantId, conn, providerEventId, "PAYMENT_WEBHOOK_EVENT_INVALID", AuditResult.FAILURE, dbNow);
            return IngestOutcome.rejected(
                    ApiErrorCode.PAYMENT_VERIFICATION_FAILED, "Webhook event type is missing or invalid.");
        }

        SanitizedPayload sanitized = extractSanitizedPayload(providerEventId, eventType, accountId, root);
        UUID eventRowId = UUID.randomUUID();
        EnvelopeCiphertext encPayload =
                cryptoService.encryptWebhookPayload(tenantId, eventRowId, conn.mode(), serializeSanitized(sanitized));

        WebhookEventStatus initialStatus =
                SUPPORTED_EVENTS.contains(eventType) ? WebhookEventStatus.RECEIVED : WebhookEventStatus.IGNORED;
        WebhookEvent candidate = new WebhookEvent(
                eventRowId,
                tenantId,
                conn.id(),
                conn.connectionRef(),
                conn.provider(),
                conn.mode(),
                conn.externalAccountId(),
                providerEventId,
                eventType,
                sanitized.providerOrderId(),
                sanitized.providerPaymentId(),
                payloadHash,
                encPayload.ciphertext(),
                encPayload.encryptionKeyId(),
                verifiedSecretVersion,
                initialStatus,
                false,
                0,
                0,
                properties.webhook().maxAttempts(),
                initialStatus == WebhookEventStatus.RECEIVED ? dbNow : null,
                null,
                0L,
                null,
                dbNow,
                initialStatus == WebhookEventStatus.IGNORED ? dbNow : null,
                null,
                1L,
                dbNow,
                dbNow);

        InsertOutcome insertOutcome = webhookRepository.insertIfAbsent(candidate);
        if (insertOutcome.inserted()) {
            recordSafeAudit(tenantId, conn, providerEventId, "PAYMENT_WEBHOOK_ACCEPTED", AuditResult.SUCCESS, dbNow);
            incrementMetric("accepted", initialStatus.name().toLowerCase());
            return IngestOutcome.accepted(
                    new WebhookAckResponse(true, eventRowId, providerEventId, eventType, initialStatus, false, false));
        }

        WebhookEvent existing = insertOutcome.event();
        if (existing.payloadHash().equals(payloadHash)) {
            incrementMetric("duplicate", "identical");
            return IngestOutcome.accepted(new WebhookAckResponse(
                    true,
                    existing.id(),
                    existing.providerEventId(),
                    existing.eventType(),
                    existing.status(),
                    true,
                    false));
        }

        webhookRepository.recordConflictAnomaly(
                tenantId,
                existing.id(),
                SafeMetadataSanitizer.sanitizeSummary("Conflicting payload for event " + providerEventId, 255),
                dbNow);
        recordSafeAudit(
                tenantId, conn, providerEventId, "PAYMENT_WEBHOOK_CONFLICTING_EVENT", AuditResult.FAILURE, dbNow);
        incrementMetric("duplicate", "conflict");
        return IngestOutcome.rejected(
                ApiErrorCode.IDEMPOTENCY_CONFLICT,
                "Webhook event ID already exists with different authenticated content.");
    }

    private Long verifyAgainstAllowedSecrets(
            PaymentConnection conn,
            WebhookSecretsBundle secrets,
            byte[] rawBodyBytes,
            String signatureHex,
            Instant dbNow) {
        WebhookSecretCandidate active = secrets.active();
        if (active != null && verifier.verifyRawBytes(active.secret(), rawBodyBytes, signatureHex)) {
            return active.secretVersion();
        }
        WebhookSecretCandidate previous = secrets.previous();
        if (previous != null
                && conn.previousWebhookSecretExpiresAt() != null
                && conn.previousWebhookSecretExpiresAt().isAfter(dbNow)
                && verifier.verifyRawBytes(previous.secret(), rawBodyBytes, signatureHex)) {
            return previous.secretVersion();
        }
        return null;
    }

    private JsonNode parseVerifiedJson(byte[] rawBodyBytes) {
        try {
            JsonNode tree = objectMapper.readTree(rawBodyBytes);
            if (tree == null || !tree.isObject()) {
                throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Webhook JSON payload must be an object.");
            }
            return tree;
        } catch (CommerceOsException ex) {
            throw ex;
        } catch (Exception ex) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "Webhook JSON payload could not be parsed.");
        }
    }

    private String serializeSanitized(SanitizedPayload sanitized) {
        try {
            return objectMapper.writeValueAsString(sanitized);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize sanitized webhook payload", ex);
        }
    }

    private static SanitizedPayload extractSanitizedPayload(
            String providerEventId, String eventType, String accountId, JsonNode root) {
        JsonNode paymentEntity = root.path("payload").path("payment").path("entity");
        JsonNode orderEntity = root.path("payload").path("order").path("entity");
        JsonNode refundEntity = root.path("payload").path("refund").path("entity");

        String providerOrderId = firstNonBlank(textOrNull(paymentEntity, "order_id"), textOrNull(orderEntity, "id"));
        String providerPaymentId =
                firstNonBlank(textOrNull(paymentEntity, "id"), textOrNull(refundEntity, "payment_id"));
        String paymentStatus = textOrNull(paymentEntity, "status");
        Boolean captured =
                paymentEntity.has("captured") && !paymentEntity.path("captured").isNull()
                        ? paymentEntity.path("captured").asBoolean()
                        : null;
        Long amountPaise = eventType.startsWith("refund.")
                ? extractPositiveOrZeroLong(refundEntity, paymentEntity, "amount")
                : extractPositiveOrZeroLong(paymentEntity, orderEntity, "amount");
        String currency = firstNonBlank(
                textOrNull(refundEntity, "currency"),
                firstNonBlank(textOrNull(paymentEntity, "currency"), textOrNull(orderEntity, "currency")));
        String orderStatus = textOrNull(orderEntity, "status");
        String providerRefundId = textOrNull(refundEntity, "id");
        String refundStatus = textOrNull(refundEntity, "status");
        String refundReceipt = textOrNull(refundEntity, "receipt");
        String refundSpeedRequested = textOrNull(refundEntity, "speed_requested");
        String refundSpeedProcessed = textOrNull(refundEntity, "speed_processed");
        String safeErrCode = SafeMetadataSanitizer.sanitizeSummary(
                firstNonBlank(textOrNull(refundEntity, "error_code"), textOrNull(paymentEntity, "error_code")), 64);
        String safeErrDesc = SafeMetadataSanitizer.sanitizeSummary(
                firstNonBlank(
                        textOrNull(refundEntity, "error_description"), textOrNull(paymentEntity, "error_description")),
                255);
        Long createdAtEpoch = root.has("created_at") && !root.path("created_at").isNull()
                ? root.path("created_at").asLong()
                : null;
        return new SanitizedPayload(
                providerEventId,
                eventType,
                accountId,
                providerOrderId,
                providerPaymentId,
                paymentStatus,
                captured,
                amountPaise,
                currency,
                orderStatus,
                providerRefundId,
                refundStatus,
                refundReceipt,
                refundSpeedRequested,
                refundSpeedProcessed,
                safeErrCode,
                safeErrDesc,
                createdAtEpoch);
    }

    private static Long extractPositiveOrZeroLong(JsonNode primary, JsonNode secondary, String field) {
        if (primary.has(field) && primary.path(field).isNumber()) {
            return primary.path(field).asLong();
        }
        if (secondary.has(field) && secondary.path(field).isNumber()) {
            return secondary.path(field).asLong();
        }
        return null;
    }

    private static String validateRequiredEventId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "X-Razorpay-Event-Id header is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 128) {
            throw CommerceOsException.of(ApiErrorCode.BAD_REQUEST, "X-Razorpay-Event-Id exceeds max length.");
        }
        return trimmed;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.path(field).isNull()) {
            return null;
        }
        String s = node.path(field).asString();
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String firstNonBlank(String a, String b) {
        return (a != null && !a.isBlank()) ? a : b;
    }

    private static String sha256Hex(byte[] rawBytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawBytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void recordSafeAudit(
            UUID tenantId,
            PaymentConnection conn,
            String providerEventId,
            String action,
            AuditResult result,
            Instant now) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("connectionId", conn.id().toString());
        meta.put("connectionRef", conn.connectionRef());
        meta.put("mode", conn.mode().name());
        meta.put("providerEventId", SafeMetadataSanitizer.sanitizeSummary(providerEventId, 128));
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "razorpay-webhook",
                ActorType.SYSTEM,
                null,
                action,
                "payment_connection:" + conn.id(),
                result,
                meta,
                now,
                MDC.get("correlationId")));
    }

    private void incrementMetric(String outcome, String reason) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.payments.webhooks.ingested", "outcome", outcome, "reason", reason)
                    .increment();
        }
    }

    private record IngestOutcome(WebhookAckResponse ack, ApiErrorCode rejectedCode, String rejectedMessage) {
        static IngestOutcome accepted(WebhookAckResponse ack) {
            return new IngestOutcome(ack, null, null);
        }

        static IngestOutcome rejected(ApiErrorCode code, String msg) {
            return new IngestOutcome(null, code, msg);
        }
    }
}
