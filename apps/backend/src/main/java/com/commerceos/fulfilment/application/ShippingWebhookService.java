package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.domain.ShippingWebhookEvent;
import com.commerceos.fulfilment.domain.ShippingWebhookEvent.SanitizedShippingPayload;
import com.commerceos.fulfilment.domain.ShippingWebhookEventStatus;
import com.commerceos.fulfilment.domain.ShiprocketStatusPolicy;
import com.commerceos.fulfilment.domain.ShiprocketStatusPolicy.MappedStatus;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.fulfilment.internal.persistence.ShippingConnectionJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingConnectionJdbcRepository.ConnectionRoutingLookup;
import com.commerceos.fulfilment.internal.persistence.ShippingWebhookEventJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingWebhookEventJdbcRepository.InsertOutcome;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService.EnvelopeCiphertext;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService.WebhookSecretCandidate;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService.WebhookSecretsBundle;
import com.commerceos.fulfilment.internal.security.ShippingWebhookSecretVerifier;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import jakarta.servlet.http.HttpServletRequest;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Raw-body-authenticated, replay-safe shipping webhook ingestion service using pre-tenant routing
 * by opaque {@code connectionRef}, fail-closed rate limiting, constant-time {@code x-api-key}
 * verification with a 24-hour rotation grace window, encrypted minimal payload storage, and atomic
 * conflicting-duplicate detection.
 */
@Service
public class ShippingWebhookService {

    private static final Pattern CONNECTION_REF_PATTERN = Pattern.compile("^sconn_[A-Za-z0-9_-]{8,56}$");

    private final ShippingConnectionJdbcRepository connectionRepository;
    private final ShippingWebhookEventJdbcRepository webhookRepository;
    private final ShippingEnvelopeCryptoService cryptoService;
    private final ShippingWebhookSecretVerifier verifier;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PublicRateLimiter rateLimiter;
    private final ShippingProperties properties;
    private final ObjectMapper objectMapper;
    private final AuditRecorder auditRecorder;

    public ShippingWebhookService(
            ShippingConnectionJdbcRepository connectionRepository,
            ShippingWebhookEventJdbcRepository webhookRepository,
            ShippingEnvelopeCryptoService cryptoService,
            ShippingWebhookSecretVerifier verifier,
            TenantTransactionExecutor tenantTxExecutor,
            PublicRateLimiter rateLimiter,
            ShippingProperties properties,
            ObjectMapper objectMapper,
            AuditRecorder auditRecorder) {
        this.connectionRepository = Objects.requireNonNull(connectionRepository);
        this.webhookRepository = Objects.requireNonNull(webhookRepository);
        this.cryptoService = Objects.requireNonNull(cryptoService);
        this.verifier = Objects.requireNonNull(verifier);
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.properties = Objects.requireNonNull(properties);
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.auditRecorder = Objects.requireNonNull(auditRecorder);
    }

    public record ShippingWebhookAckResponse(
            boolean accepted,
            UUID webhookEventId,
            String dedupKey,
            String eventType,
            ShippingWebhookEventStatus status,
            boolean duplicate,
            boolean conflictAnomalyRecorded) {}

    public ShippingWebhookAckResponse ingestShiprocketWebhook(
            String connectionRef,
            String eventIdHeader,
            String apiKeyHeader,
            byte[] rawBodyBytes,
            HttpServletRequest httpRequest) {
        if (!verifier.isValidApiKeyFormat(apiKeyHeader)) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Missing or malformed shipping webhook API key header.");
        }
        if (connectionRef == null
                || !CONNECTION_REF_PATTERN.matcher(connectionRef.trim()).matches()) {
            throw CommerceOsException.notFound("Shipping webhook connection was not found.");
        }
        String cleanRef = connectionRef.trim();
        ConnectionRoutingLookup routing = connectionRepository
                .resolveRoutingByConnectionRef(cleanRef)
                .orElseThrow(() -> CommerceOsException.notFound("Shipping webhook connection was not found."));

        rateLimiter.checkTenantIpLimit(
                "ship_wh:" + cleanRef,
                routing.tenantId(),
                httpRequest,
                properties.rateLimit().maxRequestsPerIp(),
                properties.rateLimit().window(),
                properties.rateLimit().outagePolicy());

        if ("SUSPENDED".equals(routing.tenantStatus()) || "ARCHIVED".equals(routing.tenantStatus())) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANT_SUSPENDED, "Workspace tenant cannot accept shipping webhook deliveries.");
        }
        if (routing.provider() != ShippingProvider.SHIPROCKET) {
            throw CommerceOsException.of(
                    ApiErrorCode.SHIPPING_CONFIGURATION_INVALID, "Unsupported shipping webhook provider.");
        }

        String rawPayloadHash = sha256Hex(rawBodyBytes);
        IngestOutcome outcome = tenantTxExecutor.executeInTenantTransaction(
                routing.tenantId(),
                () -> verifyAndPersistInTx(routing, eventIdHeader, apiKeyHeader.trim(), rawBodyBytes, rawPayloadHash));

        if (outcome.rejectedCode() != null) {
            throw CommerceOsException.of(outcome.rejectedCode(), outcome.rejectedMessage());
        }
        return outcome.ack();
    }

    private IngestOutcome verifyAndPersistInTx(
            ConnectionRoutingLookup routing,
            String eventIdHeader,
            String suppliedApiKey,
            byte[] rawBodyBytes,
            String payloadHash) {
        UUID tenantId = routing.tenantId();
        ShippingConnection conn = connectionRepository
                .findById(tenantId, routing.connectionId())
                .orElseThrow(() -> CommerceOsException.notFound("Shipping connection was not found."));
        Instant dbNow = connectionRepository.dbClockNow(tenantId);

        WebhookSecretsBundle secrets = cryptoService.decryptWebhookSecrets(
                tenantId,
                conn.id(),
                conn.mode(),
                conn.encryptedWebhookSecret(),
                conn.webhookSecretVersion(),
                conn.previousEncryptedWebhookSecret(),
                conn.previousWebhookSecretVersion());

        Long verifiedSecretVersion = verifyAgainstAllowedSecrets(conn, secrets, suppliedApiKey, dbNow);
        if (verifiedSecretVersion == null) {
            recordSafeAudit(
                    tenantId,
                    conn,
                    payloadHash.substring(0, 12),
                    "SHIPROCKET_WEBHOOK_AUTH_REJECTED",
                    AuditResult.FAILURE,
                    dbNow);
            return IngestOutcome.rejected(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Shiprocket webhook API key verification failed.");
        }

        JsonNode root = parseVerifiedJson(rawBodyBytes);
        SanitizedShippingPayload sanitized = extractSanitizedPayload(eventIdHeader, payloadHash, root);
        ShippingWebhookEventStatus initialStatus = resolveInitialStatus(sanitized);

        UUID eventRowId = UUID.randomUUID();
        EnvelopeCiphertext encPayload =
                cryptoService.encryptWebhookPayload(tenantId, eventRowId, conn.mode(), serializeSanitized(sanitized));

        ShippingWebhookEvent candidate = new ShippingWebhookEvent(
                eventRowId,
                tenantId,
                conn.id(),
                conn.connectionRef(),
                conn.provider(),
                conn.mode(),
                sanitized.dedupKey(),
                sanitized.eventType(),
                sanitized.providerOrderId(),
                sanitized.providerShipmentId(),
                sanitized.awbCode(),
                sanitized.statusCode(),
                payloadHash,
                encPayload.ciphertext(),
                encPayload.encryptionKeyId(),
                verifiedSecretVersion,
                initialStatus,
                false,
                0,
                0,
                properties.webhook().maxAttempts(),
                initialStatus == ShippingWebhookEventStatus.RECEIVED ? dbNow : null,
                null,
                0L,
                null,
                dbNow,
                initialStatus == ShippingWebhookEventStatus.IGNORED ? dbNow : null,
                null,
                1L,
                dbNow,
                dbNow);

        InsertOutcome insertOutcome = webhookRepository.insertIfAbsent(candidate);
        if (insertOutcome.inserted()) {
            recordSafeAudit(
                    tenantId, conn, sanitized.dedupKey(), "SHIPROCKET_WEBHOOK_ACCEPTED", AuditResult.SUCCESS, dbNow);
            return IngestOutcome.accepted(new ShippingWebhookAckResponse(
                    true, eventRowId, sanitized.dedupKey(), sanitized.eventType(), initialStatus, false, false));
        }

        ShippingWebhookEvent existing = insertOutcome.event();
        if (existing.payloadHash().equals(payloadHash)) {
            return IngestOutcome.accepted(new ShippingWebhookAckResponse(
                    true, existing.id(), existing.dedupKey(), existing.eventType(), existing.status(), true, false));
        }

        webhookRepository.recordConflictAnomaly(
                tenantId,
                existing.id(),
                SafeMetadataSanitizer.sanitizeSummary("Conflicting payload for shipping webhook key", 255),
                dbNow);
        recordSafeAudit(
                tenantId,
                conn,
                sanitized.dedupKey(),
                "SHIPROCKET_WEBHOOK_CONFLICTING_EVENT",
                AuditResult.FAILURE,
                dbNow);
        return IngestOutcome.rejected(
                ApiErrorCode.IDEMPOTENCY_CONFLICT, "Webhook event key already exists with different content.");
    }

    private Long verifyAgainstAllowedSecrets(
            ShippingConnection conn, WebhookSecretsBundle secrets, String suppliedKey, Instant dbNow) {
        WebhookSecretCandidate active = secrets.active();
        if (active != null && verifier.verifyConstantTime(active.secret(), suppliedKey)) {
            return active.secretVersion();
        }
        WebhookSecretCandidate previous = secrets.previous();
        if (previous != null
                && conn.previousWebhookSecretExpiresAt() != null
                && conn.previousWebhookSecretExpiresAt().isAfter(dbNow)
                && verifier.verifyConstantTime(previous.secret(), suppliedKey)) {
            return previous.secretVersion();
        }
        return null;
    }

    private static ShippingWebhookEventStatus resolveInitialStatus(SanitizedShippingPayload p) {
        MappedStatus mapped = ShiprocketStatusPolicy.resolveStatus(p.statusCode(), p.rawStatus());
        boolean relevant = mapped.targetState() != null || mapped.externalCancelled() || p.rawStatus() != null;
        return relevant ? ShippingWebhookEventStatus.RECEIVED : ShippingWebhookEventStatus.IGNORED;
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

    private String serializeSanitized(SanitizedShippingPayload sanitized) {
        try {
            return objectMapper.writeValueAsString(sanitized);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize shipping webhook payload", ex);
        }
    }

    private static SanitizedShippingPayload extractSanitizedPayload(
            String eventIdHeader, String payloadHash, JsonNode root) {
        String dedupKey = normalizeDedupKey(eventIdHeader, payloadHash);
        String awbCode = textOrNull(root, "awb");
        if (awbCode == null) {
            awbCode = textOrNull(root, "awb_code");
        }
        String providerShipmentId = textOrNull(root, "shipment_id");
        String providerOrderId = firstNonBlank(textOrNull(root, "sr_order_id"), textOrNull(root, "order_id"));
        Integer statusCode = intOrNull(root, "current_status_id", "shipment_status_id");
        String rawStatus = SafeMetadataSanitizer.sanitizeSummary(textOrNull(root, "current_status"), 120);
        String courierName = SafeMetadataSanitizer.sanitizeSummary(textOrNull(root, "courier_name"), 120);
        String activity = SafeMetadataSanitizer.sanitizeSummary(extractLatestActivity(root, rawStatus), 240);
        String occurredAtRaw = firstNonBlank(textOrNull(root, "current_timestamp"), textOrNull(root, "event_time"));
        MappedStatus mapped = ShiprocketStatusPolicy.resolveStatus(statusCode, rawStatus);
        String eventType = buildEventType(mapped, rawStatus);
        return new SanitizedShippingPayload(
                dedupKey,
                eventType,
                providerOrderId,
                providerShipmentId,
                awbCode,
                courierName,
                statusCode,
                rawStatus,
                activity,
                occurredAtRaw,
                mapped.externalCancelled());
    }

    private static String normalizeDedupKey(String eventIdHeader, String payloadHash) {
        if (eventIdHeader != null && !eventIdHeader.isBlank()) {
            String trimmed = eventIdHeader.trim();
            return trimmed.length() <= 128
                    ? trimmed
                    : "h:" + sha256Hex(trimmed.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return "sha256:" + payloadHash;
    }

    private static String buildEventType(MappedStatus mapped, String rawStatus) {
        if (mapped.targetState() != null) {
            return "tracking." + mapped.targetState().name().toLowerCase();
        }
        if (mapped.externalCancelled()) {
            return "tracking.cancelled";
        }
        if (rawStatus != null && !rawStatus.isBlank()) {
            String slug = rawStatus.toLowerCase().replaceAll("[^a-z0-9]+", "_");
            String trimmed = slug.length() > 48 ? slug.substring(0, 48) : slug;
            return "tracking." + trimmed;
        }
        return "tracking.unknown";
    }

    private static String extractLatestActivity(JsonNode root, String fallback) {
        JsonNode scans = root.path("scans");
        if (scans.isArray() && !scans.isEmpty()) {
            JsonNode latest = scans.get(scans.size() - 1);
            String act = firstNonBlank(textOrNull(latest, "activity"), textOrNull(latest, "sr-status-label"));
            if (act != null) {
                return act;
            }
        }
        return fallback;
    }

    private static Integer intOrNull(JsonNode root, String primary, String secondary) {
        if (root.has(primary) && root.get(primary).isNumber()) {
            return root.get(primary).asInt();
        }
        if (root.has(secondary) && root.get(secondary).isNumber()) {
            return root.get(secondary).asInt();
        }
        return null;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        String raw = node.get(field).asString();
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    private static String firstNonBlank(String a, String b) {
        return (a != null && !a.isBlank()) ? a : (b != null && !b.isBlank() ? b : null);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void recordSafeAudit(
            UUID tenantId, ShippingConnection conn, String dedupKey, String action, AuditResult result, Instant now) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("connectionRef", conn.connectionRef());
        meta.put("mode", conn.mode().name());
        meta.put("dedupKey", SafeMetadataSanitizer.sanitizeSummary(dedupKey, 64));
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "shiprocket-webhook",
                ActorType.SYSTEM,
                null,
                action,
                "shipping_connection:" + conn.id(),
                result,
                SafeMetadataSanitizer.sanitizeMap(meta),
                now,
                MDC.get("correlationId")));
    }

    private record IngestOutcome(ApiErrorCode rejectedCode, String rejectedMessage, ShippingWebhookAckResponse ack) {
        static IngestOutcome accepted(ShippingWebhookAckResponse ack) {
            return new IngestOutcome(null, null, ack);
        }

        static IngestOutcome rejected(ApiErrorCode code, String msg) {
            return new IngestOutcome(code, msg, null);
        }
    }
}
