package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.platformops.internal.retention.OutboxPayloadRedactionPolicy;
import com.commerceos.platformops.internal.retention.OutboxPayloadRedactionPolicy.RedactionDecision;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OutboxPayloadRedactionPolicyUnitTests {

    private final JsonMapper jsonMapper =
            JsonMapper.builder().findAndAddModules().build();
    private final OutboxPayloadRedactionPolicy policy = new OutboxPayloadRedactionPolicy(jsonMapper);

    @Test
    void allowlistsEssentialFieldsAndStripsUnexpectedPiiFromSupportedSchemas() {
        UUID orderId = UUID.randomUUID();
        UUID shipmentId = UUID.randomUUID();
        String dirtyPayload = """
                {
                  "orderId": "%s",
                  "shipmentId": "%s",
                  "carrier": "BlueDart",
                  "trackingNumber": "BD123456",
                  "state": "SHIPPED",
                  "customerEmail": "asha@kitroom.in",
                  "phone": "+919876543210",
                  "customerName": "Asha Rao",
                  "shippingAddress": {"line1": "Secret St"},
                  "presignedUrl": "https://minio.local/bucket/doc.pdf?X-Amz-Signature=deadbeef",
                  "reason": "Call me on 9876543210 before delivery"
                }
                """.formatted(orderId, shipmentId);

        RedactionDecision decision = policy.redact("fulfilment.shipment.dispatched.v1", 1, dirtyPayload, false);

        assertThat(decision.schemaKnown()).isTrue();
        assertThat(decision.replayEligibleAfterRedaction()).isTrue();
        assertThat(decision.policy()).isEqualTo(OutboxPayloadRedactionPolicy.POLICY_ALLOWLIST_30D);
        assertThat(decision.replayBlockedReason()).isNull();

        JsonNode sanitized = jsonMapper.readTree(decision.sanitizedPayloadJson());
        assertThat(sanitized.path("orderId").asString()).isEqualTo(orderId.toString());
        assertThat(sanitized.path("shipmentId").asString()).isEqualTo(shipmentId.toString());
        assertThat(sanitized.path("carrier").asString()).isEqualTo("BlueDart");
        assertThat(sanitized.path("trackingNumber").asString()).isEqualTo("BD123456");
        assertThat(sanitized.has("customerEmail")).isFalse();
        assertThat(sanitized.has("phone")).isFalse();
        assertThat(sanitized.has("customerName")).isFalse();
        assertThat(sanitized.has("shippingAddress")).isFalse();
        assertThat(sanitized.has("presignedUrl")).isFalse();
        assertThat(sanitized.has("reason")).isFalse();
    }

    @Test
    void redactsUnknownSchemasMalformedPayloadsAndInsufficientNotificationReferencesSafely() {
        RedactionDecision unknownSchema =
                policy.redact("custom.legacy.event.v9", 1, "{\"email\":\"pii@test.in\"}", false);
        assertThat(unknownSchema.schemaKnown()).isFalse();
        assertThat(unknownSchema.replayEligibleAfterRedaction()).isFalse();
        assertThat(unknownSchema.policy()).isEqualTo(OutboxPayloadRedactionPolicy.POLICY_UNSUPPORTED_SCHEMA);
        assertThat(unknownSchema.replayBlockedReason())
                .isEqualTo(OutboxPayloadRedactionPolicy.BLOCKED_UNSUPPORTED_SCHEMA);
        assertThat(unknownSchema.sanitizedPayloadJson()).doesNotContain("pii@test.in");

        RedactionDecision wrongVersion =
                policy.redact("orders.confirmed.v1", 2, "{\"orderId\":\"" + UUID.randomUUID() + "\"}", false);
        assertThat(wrongVersion.schemaKnown()).isFalse();
        assertThat(wrongVersion.replayEligibleAfterRedaction()).isFalse();

        RedactionDecision missingOrderId = policy.redact("orders.confirmed.v1", 1, "{\"grandTotalPaise\":1000}", false);
        assertThat(missingOrderId.schemaKnown()).isTrue();
        assertThat(missingOrderId.replayEligibleAfterRedaction()).isFalse();
        assertThat(missingOrderId.replayBlockedReason())
                .isEqualTo(OutboxPayloadRedactionPolicy.BLOCKED_INSUFFICIENT_PAYLOAD);
    }

    @Test
    void customerPrivacyErasureStripsRequesterHashAndBlocksReplay() {
        UUID reqId = UUID.randomUUID();
        UUID custId = UUID.randomUUID();
        String privacyPayload = """
                {
                  "requestId": "%s",
                  "customerId": "%s",
                  "type": "DELETE",
                  "decision": "FULFILLED",
                  "requesterRefHash": "secret-hash-123"
                }
                """.formatted(reqId, custId);

        RedactionDecision decision = policy.redact("customers.privacy.completed.v1", 1, privacyPayload, true);
        assertThat(decision.schemaKnown()).isTrue();
        assertThat(decision.replayEligibleAfterRedaction()).isFalse();
        assertThat(decision.policy()).isEqualTo(OutboxPayloadRedactionPolicy.POLICY_PRIVACY_ERASURE);
        assertThat(decision.replayBlockedReason()).isEqualTo(OutboxPayloadRedactionPolicy.BLOCKED_CUSTOMER_ANONYMIZED);
        JsonNode json = jsonMapper.readTree(decision.sanitizedPayloadJson());
        assertThat(json.has("requesterRefHash")).isFalse();
        assertThat(json.path("requestId").asString()).isEqualTo(reqId.toString());
    }
}
