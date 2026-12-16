package com.commerceos.platformops.internal.retention;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Schema-aware allowlist redaction policy for {@code public.outbox_events.safe_payload}.
 * Preserves strictly allowlisted non-PII business identifiers, monetary totals, and status metadata
 * per supported schema while stripping unexpected/personal fields and blocking replay when
 * unknown schemas, missing essential IDs, or DPDP customer erasure make replay unsafe.
 */
@Component
public class OutboxPayloadRedactionPolicy {

    public static final String POLICY_ALLOWLIST_30D = "OUTBOX_ALLOWLIST_30D_REDACTED";
    public static final String POLICY_UNSUPPORTED_SCHEMA = "OUTBOX_UNSUPPORTED_SCHEMA_REDACTED";
    public static final String POLICY_PRIVACY_ERASURE = "OUTBOX_PRIVACY_ERASURE_REDACTED";

    public static final String BLOCKED_UNSUPPORTED_SCHEMA = "UNSUPPORTED_OR_REDACTED_SCHEMA";
    public static final String BLOCKED_INSUFFICIENT_PAYLOAD = "REDACTION_INSUFFICIENT_PAYLOAD";
    public static final String BLOCKED_CUSTOMER_ANONYMIZED = "CUSTOMER_ANONYMIZED";

    private static final Pattern EMAIL_PATTERN = Pattern.compile("(?i)[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}");
    private static final Pattern PRESIGNED_URL_PATTERN =
            Pattern.compile("(?i)https?://\\S*(x-amz-signature|signature=|token=|expires=)\\S*");

    private static final Set<String> ORDER_NOTIFICATION_EVENT_TYPES = Set.of(
            "orders.confirmed.v1",
            "payments.captured.v1",
            "orders.cancellation_requested.v1",
            "orders.cancellation_applied.v1",
            "orders.cancellation_rejected.v1",
            "fulfilment.shipment.dispatched.v1",
            "fulfilment.shipment.delivered.v1",
            "fulfilment.shipment.exception.v1",
            "fulfilment.shipment.rto.v1",
            "RETURN_REQUESTED.v1",
            "RETURN_APPROVED.v1",
            "RETURN_REJECTED.v1",
            "RETURN_RECEIVED.v1",
            "RETURN_INSPECTED.v1",
            "orders.exchange.created.v1",
            "orders.exchange.stock_unavailable_fallback.v1",
            "payments.refund_required.v1",
            "payments.refund_initiated.v1",
            "payments.refund_succeeded.v1",
            "payments.refund_failed.v1",
            "orders.credit_note_issued.v1");

    private static final Set<String> EXCHANGE_ORDER_ID_EVENTS =
            Set.of("orders.exchange.created.v1", "orders.exchange.stock_unavailable_fallback.v1");

    private static final Set<String> ALLOWED_NOTIFICATION_VARIABLE_KEYS = Set.of(
            "orderDisplayNumber",
            "templateVersion",
            "documentNumber",
            "grandTotalPaise",
            "amountPaise",
            "currency",
            "carrier",
            "trackingNumber",
            "creditNoteNumber");

    private static final Map<String, Set<String>> V1_ALLOWLISTS = buildAllowlists();

    private final JsonMapper jsonMapper;

    public OutboxPayloadRedactionPolicy(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public RedactionDecision redact(
            String eventType, int schemaVersion, String safePayloadJson, boolean customerPrivacyErasure) {
        if (eventType == null || schemaVersion != 1 || safePayloadJson == null || safePayloadJson.isBlank()) {
            return unsupportedDecision(customerPrivacyErasure);
        }

        JsonNode root;
        try {
            root = jsonMapper.readTree(safePayloadJson);
        } catch (RuntimeException ex) {
            return unsupportedDecision(customerPrivacyErasure);
        }
        if (root == null || !root.isObject()) {
            return unsupportedDecision(customerPrivacyErasure);
        }

        if (eventType.startsWith("notification.")) {
            return redactNotificationIntent(root, customerPrivacyErasure);
        }

        Set<String> allowedKeys = V1_ALLOWLISTS.get(eventType);
        if (allowedKeys == null) {
            return unsupportedDecision(customerPrivacyErasure);
        }

        Map<String, Object> sanitized = copyAllowlistedFields(root, allowedKeys);
        String policy = customerPrivacyErasure ? POLICY_PRIVACY_ERASURE : POLICY_ALLOWLIST_30D;
        String blockedReason = resolveBlockedReason(eventType, sanitized, customerPrivacyErasure);
        return new RedactionDecision(true, blockedReason == null, policy, blockedReason, toJson(sanitized));
    }

    private RedactionDecision redactNotificationIntent(JsonNode root, boolean customerPrivacyErasure) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        copyPrimitiveIfPresent(root, "templateKey", sanitized);
        if (!customerPrivacyErasure) {
            copyPrimitiveIfPresent(root, "recipientRef", sanitized);
        }
        if (root.has("variables") && root.get("variables").isObject()) {
            Map<String, Object> vars = copyAllowlistedFields(root.get("variables"), ALLOWED_NOTIFICATION_VARIABLE_KEYS);
            if (!vars.isEmpty()) {
                sanitized.put("variables", vars);
            }
        }
        String policy = customerPrivacyErasure ? POLICY_PRIVACY_ERASURE : POLICY_ALLOWLIST_30D;
        String blockedReason = customerPrivacyErasure ? BLOCKED_CUSTOMER_ANONYMIZED : null;
        if (blockedReason == null && !sanitized.containsKey("templateKey")) {
            blockedReason = BLOCKED_INSUFFICIENT_PAYLOAD;
        }
        return new RedactionDecision(true, blockedReason == null, policy, blockedReason, toJson(sanitized));
    }

    private RedactionDecision unsupportedDecision(boolean customerPrivacyErasure) {
        String policy = customerPrivacyErasure ? POLICY_PRIVACY_ERASURE : POLICY_UNSUPPORTED_SCHEMA;
        String blocked = customerPrivacyErasure ? BLOCKED_CUSTOMER_ANONYMIZED : BLOCKED_UNSUPPORTED_SCHEMA;
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("_redacted", true);
        marker.put("schemaKnown", false);
        marker.put("policy", policy);
        return new RedactionDecision(false, false, policy, blocked, toJson(marker));
    }

    private String resolveBlockedReason(
            String eventType, Map<String, Object> sanitized, boolean customerPrivacyErasure) {
        if (customerPrivacyErasure) {
            return BLOCKED_CUSTOMER_ANONYMIZED;
        }
        if (!ORDER_NOTIFICATION_EVENT_TYPES.contains(eventType)) {
            return null;
        }
        String requiredField = EXCHANGE_ORDER_ID_EVENTS.contains(eventType) ? "originalOrderId" : "orderId";
        Object rawOrderId = sanitized.get(requiredField);
        if (rawOrderId == null || !isValidUuid(String.valueOf(rawOrderId))) {
            return BLOCKED_INSUFFICIENT_PAYLOAD;
        }
        return null;
    }

    private Map<String, Object> copyAllowlistedFields(JsonNode node, Set<String> allowedKeys) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : allowedKeys) {
            copyPrimitiveIfPresent(node, key, out);
        }
        return out;
    }

    private static void copyPrimitiveIfPresent(JsonNode node, String key, Map<String, Object> target) {
        if (!node.hasNonNull(key)) {
            return;
        }
        JsonNode child = node.get(key);
        if (child.isBoolean()) {
            target.put(key, child.asBoolean());
            return;
        }
        if (child.isIntegralNumber()) {
            target.put(key, child.asLong());
            return;
        }
        if (child.isFloatingPointNumber()) {
            target.put(key, child.decimalValue());
            return;
        }
        if (child.isString()) {
            String sanitized = sanitizeSafeString(child.asString());
            if (sanitized != null) {
                target.put(key, sanitized);
            }
        }
    }

    private static String sanitizeSafeString(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = SafeMetadataSanitizer.sanitizeSummary(raw.trim(), 160);
        if (trimmed.isBlank()
                || EMAIL_PATTERN.matcher(trimmed).find()
                || PRESIGNED_URL_PATTERN.matcher(trimmed).find()) {
            return null;
        }
        return trimmed;
    }

    private static boolean isValidUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private String toJson(Map<String, Object> map) {
        return jsonMapper.writeValueAsString(map);
    }

    private static Map<String, Set<String>> buildAllowlists() {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        registerOrderAndPaymentAllowlists(map);
        registerFulfilmentAndOpsAllowlists(map);
        return Map.copyOf(map);
    }

    private static void registerOrderAndPaymentAllowlists(Map<String, Set<String>> map) {
        Set<String> cancellation = Set.of(
                "cancellationRequestId",
                "orderId",
                "orderDisplayNumber",
                "status",
                "refundId",
                "amountPaise",
                "currency",
                "reasonCode");
        Set<String> refund = Set.of(
                "refundId",
                "orderId",
                "paymentTransactionId",
                "codCollectionId",
                "status",
                "executionStage",
                "refundChannel",
                "amountPaise",
                "currency",
                "reasonCode");
        Set<String> cod = Set.of("codCollectionId", "orderId", "status", "amountPaise", "currency", "reasonCode");

        map.put(
                "orders.created.v1",
                Set.of("orderId", "orderDisplayNumber", "grandTotalPaise", "currency", "paymentMethod", "status"));
        map.put(
                "orders.confirmed.v1",
                Set.of(
                        "orderId",
                        "orderDisplayNumber",
                        "grandTotalPaise",
                        "currency",
                        "paymentMethod",
                        "exchangeId",
                        "replacementOrderId"));
        map.put("orders.completed.v1", Set.of("orderId", "orderDisplayNumber", "status"));
        map.put(
                "orders.invoice_issued.v1",
                Set.of(
                        "orderId",
                        "orderDisplayNumber",
                        "shipmentId",
                        "invoiceId",
                        "invoiceNumber",
                        "documentKind",
                        "grandTotalPaise",
                        "currency",
                        "issuedAt"));
        map.put(
                "payments.captured.v1",
                Set.of(
                        "orderId",
                        "orderDisplayNumber",
                        "amountPaise",
                        "grandTotalPaise",
                        "currency",
                        "paymentMethod",
                        "exchangeId",
                        "replacementOrderId",
                        "paymentTransactionId"));
        map.put("orders.cancellation_requested.v1", cancellation);
        map.put("orders.cancellation_applied.v1", cancellation);
        map.put("orders.cancellation_rejected.v1", cancellation);
        map.put("payments.refund_required.v1", refund);
        map.put("payments.refund_initiated.v1", refund);
        map.put("payments.refund_succeeded.v1", refund);
        map.put("payments.refund_failed.v1", refund);
        map.put("payments.refund_submitted.v1", refund);
        map.put("payments.refund_external_observed.v1", refund);
        map.put("payments.refund_exception.v1", refund);
        map.put(
                "orders.credit_note_issued.v1",
                Set.of(
                        "creditNoteId",
                        "creditNoteNumber",
                        "originalInvoiceId",
                        "refundId",
                        "orderId",
                        "orderDisplayNumber",
                        "grandTotalPaise",
                        "currency",
                        "issuedAt"));
        map.put("payments.cod.due.v1", cod);
        map.put("payments.cod.collected.v1", cod);
        map.put("payments.cod.reconciled.v1", cod);
        map.put("payments.cod.failed.v1", cod);
        map.put("payments.cod.returned.v1", cod);
    }

    private static void registerFulfilmentAndOpsAllowlists(Map<String, Set<String>> map) {
        Set<String> shipment = Set.of(
                "shipmentId",
                "orderId",
                "carrier",
                "trackingNumber",
                "invoiceId",
                "invoiceNumber",
                "state",
                "status",
                "providerStatusCode",
                "manualFallback",
                "reasonCode");
        Set<String> returnSchema = Set.of(
                "returnRequestId",
                "orderId",
                "shipmentId",
                "status",
                "restockQuantity",
                "quarantineQuantity",
                "refundId",
                "exchangeId",
                "resolutionType",
                "reasonCode",
                "amountPaise",
                "currency");
        Set<String> exchange = Set.of(
                "exchangeId",
                "originalOrderId",
                "replacementOrderId",
                "returnRequestId",
                "status",
                "amountPaise",
                "currency",
                "reasonCode");

        map.put("fulfilment.shipment.created.v1", shipment);
        map.put("fulfilment.shipment.packed.v1", shipment);
        map.put("fulfilment.shipment.dispatched.v1", shipment);
        map.put("fulfilment.shipment.delivered.v1", shipment);
        map.put("fulfilment.shipment.exception.v1", shipment);
        map.put("fulfilment.shipment.rto.v1", shipment);
        map.put("fulfilment.shipment.returned_to_origin.v1", shipment);
        map.put("fulfilment.shipment.manual_fallback.v1", shipment);
        map.put("RETURN_REQUESTED.v1", returnSchema);
        map.put("RETURN_APPROVED.v1", returnSchema);
        map.put("RETURN_REJECTED.v1", returnSchema);
        map.put("RETURN_RECEIVED.v1", returnSchema);
        map.put("RETURN_INSPECTED.v1", returnSchema);
        map.put("RETURN_WITHDRAWN.v1", returnSchema);
        map.put("RETURN_RESTOCKED.v1", returnSchema);
        map.put("RETURN_QUARANTINED.v1", returnSchema);
        map.put("RETURN_RTO_ASSOCIATED.v1", returnSchema);
        map.put("RETURN_RESOLVED.v1", returnSchema);
        map.put("orders.exchange.created.v1", exchange);
        map.put("orders.exchange.stock_unavailable_fallback.v1", exchange);
        map.put("MEDIA_SCAN_REQUESTED", Set.of("productId", "mediaId", "expectedContentType", "sourceChecksum"));
        map.put(
                "inventory.low_stock.v1",
                Set.of(
                        "inventoryId",
                        "variantId",
                        "locationId",
                        "available",
                        "threshold",
                        "onHand",
                        "reserved",
                        "allocated",
                        "quarantine",
                        "triggerSource",
                        "triggerOperationKey",
                        "detectedAt"));
        map.put("customers.privacy.completed.v1", Set.of("requestId", "customerId", "type", "decision"));
    }

    public record RedactionDecision(
            boolean schemaKnown,
            boolean replayEligibleAfterRedaction,
            String policy,
            String replayBlockedReason,
            String sanitizedPayloadJson) {}
}
