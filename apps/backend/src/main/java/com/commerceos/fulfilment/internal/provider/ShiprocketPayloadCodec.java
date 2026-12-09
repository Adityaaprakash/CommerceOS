package com.commerceos.fulfilment.internal.provider;

import com.commerceos.fulfilment.application.ShippingProviderPort.AwbAssignmentResult;
import com.commerceos.fulfilment.application.ShippingProviderPort.CancellationResult;
import com.commerceos.fulfilment.application.ShippingProviderPort.CourierOption;
import com.commerceos.fulfilment.application.ShippingProviderPort.CreateExternalShipmentRequest;
import com.commerceos.fulfilment.application.ShippingProviderPort.ExternalOrderLine;
import com.commerceos.fulfilment.application.ShippingProviderPort.ExternalOrderLookupResult;
import com.commerceos.fulfilment.application.ShippingProviderPort.ExternalShipmentResult;
import com.commerceos.fulfilment.application.ShippingProviderPort.PickupScheduleResult;
import com.commerceos.fulfilment.application.ShippingProviderPort.TrackingSnapshotResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Pure JSON serialization and response parsing helpers for Shiprocket REST API v1 payloads.
 */
final class ShiprocketPayloadCodec {

    private static final DateTimeFormatter SHIPROCKET_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private ShiprocketPayloadCodec() {}

    static Map<String, Object> buildAdhocOrderPayload(CreateExternalShipmentRequest req) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("order_id", req.localChannelOrderId());
        body.put("order_date", SHIPROCKET_DT.format(LocalDateTime.ofInstant(req.orderDateUtc(), ZoneOffset.UTC)));
        body.put("pickup_location", req.pickupLocationName());
        body.put("comment", req.localChannelOrderId());
        body.put("billing_customer_name", req.billingCustomerName());
        body.put("billing_last_name", req.billingLastName() == null ? "" : req.billingLastName());
        body.put("billing_address", req.billingAddress());
        body.put("billing_address_2", req.billingAddress2() == null ? "" : req.billingAddress2());
        body.put("billing_city", req.billingCity());
        body.put("billing_pincode", req.billingPostalCode());
        body.put("billing_state", req.billingState());
        body.put("billing_country", req.billingCountry());
        body.put("billing_email", req.billingEmail());
        body.put("billing_phone", req.billingPhone());
        body.put("shipping_is_billing", true);
        body.put("order_items", buildOrderItems(req.items()));
        body.put("payment_method", req.paymentMethodLabel());
        body.put("sub_total", req.subTotalInr());
        body.put("length", req.lengthCm());
        body.put("breadth", req.breadthCm());
        body.put("height", req.heightCm());
        body.put("weight", req.weightKg());
        return body;
    }

    private static List<Map<String, Object>> buildOrderItems(List<ExternalOrderLine> items) {
        List<Map<String, Object>> rows = new ArrayList<>(items.size());
        for (ExternalOrderLine line : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", line.name());
            m.put("sku", line.sku());
            m.put("units", line.units());
            m.put("selling_price", line.sellingPriceInr());
            m.put("discount", line.discountInr());
            m.put("tax", line.taxInr());
            if (line.hsn() != null && !line.hsn().isBlank()) {
                m.put("hsn", line.hsn());
            }
            rows.add(m);
        }
        return rows;
    }

    static ExternalShipmentResult parseCreateOrderResponse(ObjectMapper mapper, String rawBody) {
        try {
            JsonNode root = mapper.readTree(rawBody);
            String orderId = textOrNull(root, "order_id");
            String shipmentId = textOrNull(root, "shipment_id");
            String status = textOrNull(root, "status");
            if (orderId != null && shipmentId != null) {
                return new ExternalShipmentResult(false, orderId, shipmentId, status, null, "Created");
            }
            return new ExternalShipmentResult(
                    false,
                    orderId,
                    shipmentId,
                    status,
                    "INVALID_PROVIDER_RESPONSE",
                    safeSnippet(root, "Shiprocket response omitted order_id or shipment_id."));
        } catch (Exception ex) {
            return new ExternalShipmentResult(
                    true, null, null, null, "UNPARSEABLE_PROVIDER_RESPONSE", "Unparseable Shiprocket response.");
        }
    }

    static ExternalOrderLookupResult parseOrderLookupResponse(
            ObjectMapper mapper, String rawBody, String expectedChannelOrderId) {
        try {
            JsonNode data = mapper.readTree(rawBody).path("data");
            if (!data.isArray()) {
                return null;
            }
            for (JsonNode orderNode : data) {
                if (expectedChannelOrderId.equals(textOrNull(orderNode, "channel_order_id"))) {
                    String orderId = textOrNull(orderNode, "id");
                    String status = textOrNull(orderNode, "status");
                    JsonNode shipNode = orderNode.path("shipments").isArray()
                                    && !orderNode.path("shipments").isEmpty()
                            ? orderNode.path("shipments").get(0)
                            : orderNode.path("shipments");
                    String shipmentId = textOrNull(shipNode, "id");
                    String awb = textOrNull(shipNode, "awb");
                    String courier = textOrNull(shipNode, "courier");
                    if (orderId != null || shipmentId != null) {
                        return new ExternalOrderLookupResult(orderId, shipmentId, awb, courier, status);
                    }
                }
            }
            return null;
        } catch (Exception ex) {
            return null;
        }
    }

    static List<CourierOption> parseServiceabilityResponse(ObjectMapper mapper, String rawBody) {
        try {
            JsonNode couriers = mapper.readTree(rawBody).path("data").path("available_courier_companies");
            if (!couriers.isArray()) {
                return List.of();
            }
            List<CourierOption> list = new ArrayList<>();
            for (JsonNode c : couriers) {
                long id = c.path("courier_company_id").asLong(0L);
                String name = textOrNull(c, "courier_name");
                if (id > 0 && name != null) {
                    BigDecimal freight = decimalOrZero(c.path("freight_charge"));
                    BigDecimal codCharge = decimalOrZero(c.path("cod_charges"));
                    String etd = textOrNull(c, "estimated_delivery_days");
                    list.add(new CourierOption(id, name, freight, codCharge, etd));
                }
            }
            return List.copyOf(list);
        } catch (Exception ex) {
            return List.of();
        }
    }

    static AwbAssignmentResult parseAwbResponse(ObjectMapper mapper, String rawBody) {
        try {
            JsonNode root = mapper.readTree(rawBody);
            int assignStatus = root.path("awb_assign_status").asInt(0);
            JsonNode data = root.path("response").path("data");
            String awbCode = textOrNull(data, "awb_code");
            String courierName = textOrNull(data, "courier_name");
            String courierCompanyId = textOrNull(data, "courier_company_id");
            if (assignStatus == 1 && awbCode != null) {
                return new AwbAssignmentResult(
                        false, awbCode, courierCompanyId, courierName, "AWB_ASSIGNED", null, "Assigned");
            }
            return new AwbAssignmentResult(
                    false,
                    null,
                    courierCompanyId,
                    courierName,
                    null,
                    "AWB_ASSIGNMENT_REJECTED",
                    safeSnippet(root, "Shiprocket did not assign AWB."));
        } catch (Exception ex) {
            return new AwbAssignmentResult(
                    true, null, null, null, null, "UNPARSEABLE_PROVIDER_RESPONSE", "Unparseable AWB response.");
        }
    }

    static PickupScheduleResult parsePickupResponse(ObjectMapper mapper, String rawBody) {
        try {
            JsonNode root = mapper.readTree(rawBody);
            int pickupStatus = root.path("pickup_status").asInt(0);
            JsonNode resp = root.path("response");
            String scheduledRaw = textOrNull(resp, "pickup_scheduled_date");
            String token = textOrNull(resp, "pickup_token_number");
            Instant scheduledAt = parseFlexibleInstant(scheduledRaw);
            if (pickupStatus == 1 || scheduledAt != null || token != null) {
                return new PickupScheduleResult(false, true, scheduledAt, token, "PICKUP_SCHEDULED", null, "Scheduled");
            }
            return new PickupScheduleResult(
                    false,
                    false,
                    null,
                    null,
                    null,
                    "PICKUP_REJECTED",
                    safeSnippet(root, "Shiprocket rejected pickup generation."));
        } catch (Exception ex) {
            return new PickupScheduleResult(
                    true, false, null, null, null, "UNPARSEABLE_PROVIDER_RESPONSE", "Unparseable pickup response.");
        }
    }

    static TrackingSnapshotResult parseTrackingResponse(ObjectMapper mapper, String rawBody) {
        try {
            JsonNode td = mapper.readTree(rawBody).path("tracking_data");
            int trackStatus = td.path("track_status").asInt(0);
            JsonNode arr = td.path("shipment_track");
            if (trackStatus != 1 || !arr.isArray() || arr.isEmpty()) {
                return new TrackingSnapshotResult(
                        false, null, null, null, null, null, null, null, null, "TRACKING_NOT_FOUND", "Not found");
            }
            JsonNode first = arr.get(0);
            Integer statusId = first.has("shipment_status_id")
                            && first.get("shipment_status_id").isNumber()
                    ? first.get("shipment_status_id").asInt()
                    : null;
            return new TrackingSnapshotResult(
                    true,
                    textOrNull(first, "order_id"),
                    textOrNull(first, "shipment_id"),
                    textOrNull(first, "awb_code"),
                    textOrNull(first, "courier_name"),
                    statusId,
                    textOrNull(first, "current_status"),
                    parseFlexibleInstant(textOrNull(first, "delivered_date")),
                    textOrNull(td, "track_url"),
                    null,
                    "OK");
        } catch (Exception ex) {
            return new TrackingSnapshotResult(
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "UNPARSEABLE_TRACKING",
                    "Unparseable tracking payload");
        }
    }

    static CancellationResult parseCancelResponse(ObjectMapper mapper, String rawBody, int statusCode) {
        if (statusCode >= 200 && statusCode < 300) {
            return new CancellationResult(true, "CANCELED", null, "Cancelled in Shiprocket");
        }
        try {
            JsonNode root = mapper.readTree(rawBody);
            return new CancellationResult(false, null, "CANCEL_REJECTED", safeSnippet(root, "Cancellation failed"));
        } catch (Exception ex) {
            return new CancellationResult(false, null, "CANCEL_REJECTED", "HTTP " + statusCode);
        }
    }

    static String safeSnippet(JsonNode root, String fallback) {
        String msg = textOrNull(root, "message");
        return msg == null ? fallback : SafeMetadataSanitizer.sanitizeSummary(msg, 200);
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        String val = node.get(field).asString();
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private static BigDecimal decimalOrZero(JsonNode node) {
        if (node == null || node.isNull() || !node.isNumber()) {
            return BigDecimal.ZERO;
        }
        return node.decimalValue();
    }

    private static Instant parseFlexibleInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw);
        } catch (Exception ignored) {
            try {
                return LocalDateTime.parse(raw, SHIPROCKET_DT).toInstant(ZoneOffset.UTC);
            } catch (Exception ignored2) {
                return null;
            }
        }
    }
}
