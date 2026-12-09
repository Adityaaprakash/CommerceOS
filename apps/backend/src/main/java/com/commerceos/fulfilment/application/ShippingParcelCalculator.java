package com.commerceos.fulfilment.application;

import com.commerceos.catalog.application.CatalogReadFacade.VariantLogistics;
import com.commerceos.fulfilment.application.FulfilmentDtos.CreateShiprocketShipmentRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentItemResponse;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentResponse;
import com.commerceos.fulfilment.application.ShippingProviderPort.CreateExternalShipmentRequest;
import com.commerceos.fulfilment.application.ShippingProviderPort.ExternalOrderLine;
import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentItem;
import com.commerceos.orders.application.OrderFulfilmentPort.InvoiceSummary;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderPaymentMethod;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure server-side parcel weight, dimension, declared-value, and customer address snapshot
 * builder deriving authoritative courier payloads from persisted CommerceOS order/catalog data.
 */
final class ShippingParcelCalculator {

    private static final BigDecimal DEFAULT_DIM_CM = new BigDecimal("10.00");
    private static final BigDecimal DEFAULT_HEIGHT_CM = new BigDecimal("5.00");
    private static final BigDecimal MIN_DIM_CM = new BigDecimal("0.50");
    private static final BigDecimal MIN_WEIGHT_KG = new BigDecimal("0.050");

    private ShippingParcelCalculator() {}

    static String deriveChannelOrderId(Order order, UUID shipmentId) {
        String compact = shipmentId.toString().replace("-", "").substring(0, 8);
        return order.displayNumber().value() + "-" + compact;
    }

    static String buildTrackingUrl(String awbCode) {
        if (awbCode == null || awbCode.isBlank()) {
            return null;
        }
        return "https://shiprocket.co/tracking/" + awbCode.trim();
    }

    static BigDecimal computeTotalWeightKg(
            List<ShipmentItem> shipmentItems, Map<UUID, OrderItem> itemMap, Map<UUID, VariantLogistics> logisticsMap) {
        long totalGrams = 0L;
        for (ShipmentItem si : shipmentItems) {
            OrderItem oi = itemMap.get(si.orderItemId());
            if (oi != null) {
                VariantLogistics logistics = logisticsMap.get(oi.variantId());
                long unitGrams = logistics != null && logistics.weightG() > 0 ? logistics.weightG() : 250L;
                totalGrams = Math.addExact(totalGrams, Math.multiplyExact(unitGrams, si.quantity()));
            }
        }
        BigDecimal kg = BigDecimal.valueOf(totalGrams).divide(BigDecimal.valueOf(1000L), 3, RoundingMode.HALF_UP);
        return kg.compareTo(MIN_WEIGHT_KG) < 0 ? MIN_WEIGHT_KG : kg;
    }

    static CreateExternalShipmentRequest buildExternalRequest(
            JsonMapper jsonMapper,
            Order order,
            Shipment shipment,
            String pickupLocationName,
            List<ShipmentItem> shipmentItems,
            Map<UUID, OrderItem> itemMap,
            Map<UUID, VariantLogistics> logisticsMap,
            CreateShiprocketShipmentRequest overrides) {
        JsonNode addr = readJson(jsonMapper, shipment.addressSnapshotJson());
        JsonNode contact = readJson(jsonMapper, order.contactSnapshotJson());

        ParcelDimensionsCm dims = resolveParcelDimensions(shipmentItems, itemMap, logisticsMap, overrides);
        BigDecimal weightKg = computeTotalWeightKg(shipmentItems, itemMap, logisticsMap);
        List<ExternalOrderLine> lines = new ArrayList<>(shipmentItems.size());
        long declaredTotalPaise = 0L;
        for (ShipmentItem si : shipmentItems) {
            OrderItem oi = itemMap.get(si.orderItemId());
            if (oi != null) {
                long lineDeclaredPaise = Math.multiplyExact(oi.lineTotalPaise(), si.quantity()) / oi.orderedQty();
                declaredTotalPaise = Math.addExact(declaredTotalPaise, lineDeclaredPaise);
                BigDecimal unitPriceInr = BigDecimal.valueOf(lineDeclaredPaise)
                        .divide(BigDecimal.valueOf(si.quantity() * 100L), 2, RoundingMode.HALF_UP);
                lines.add(new ExternalOrderLine(
                        oi.titleSnapshot(),
                        oi.skuSnapshot(),
                        si.quantity(),
                        unitPriceInr.toPlainString(),
                        "0",
                        "0",
                        oi.hsnCode()));
            }
        }
        BigDecimal subTotalInr = BigDecimal.valueOf(declaredTotalPaise).movePointLeft(2);
        String fullName = firstNonBlank(text(addr, "recipientName"), text(contact, "recipientName"), "Customer");
        String[] splitName = splitFirstAndLast(fullName);

        return new CreateExternalShipmentRequest(
                deriveChannelOrderId(order, shipment.id()),
                order.createdAt(),
                pickupLocationName,
                splitName[0],
                splitName[1],
                firstNonBlank(text(addr, "line1"), "Address"),
                text(addr, "line2"),
                firstNonBlank(text(addr, "city"), "Bengaluru"),
                firstNonBlank(text(addr, "postalCode"), "560001"),
                firstNonBlank(text(addr, "stateCode"), "KA"),
                resolveCountryName(text(addr, "country")),
                firstNonBlank(text(contact, "email"), "customer@commerceos.invalid"),
                normalizePhone10(firstNonBlank(text(addr, "phone"), text(contact, "phone"), "9999999999")),
                order.paymentMethod() == OrderPaymentMethod.COD ? "COD" : "Prepaid",
                subTotalInr,
                dims.lengthCm(),
                dims.breadthCm(),
                dims.heightCm(),
                weightKg,
                lines);
    }

    static ShipmentResponse toResponse(Shipment s, List<ShipmentItem> items, InvoiceSummary inv, boolean replay) {
        List<ShipmentItemResponse> itemDtos = items.stream()
                .map(i -> new ShipmentItemResponse(i.id(), i.orderItemId(), i.quantity()))
                .toList();
        return new ShipmentResponse(
                s.id(),
                s.orderId(),
                s.originLocationId(),
                s.carrier(),
                s.trackingNumber(),
                s.trackingUrl(),
                s.state(),
                s.version(),
                s.packedAt(),
                s.shippedAt(),
                s.deliveredAt(),
                inv != null ? inv.invoiceId() : null,
                inv != null ? inv.invoiceNumber() : null,
                replay,
                itemDtos,
                s.provider(),
                s.providerOrderId(),
                s.providerShipmentId(),
                s.courierCompanyId(),
                s.pickupTokenNumber(),
                s.pickupScheduledAt(),
                s.providerRawStatus(),
                s.manualFallback());
    }

    static String extractPostalCode(JsonMapper jsonMapper, String addressJson) {
        return text(readJson(jsonMapper, addressJson), "postalCode");
    }

    static Map<UUID, OrderItem> mapOrderItems(List<OrderItem> items) {
        Map<UUID, OrderItem> map = new LinkedHashMap<>();
        for (OrderItem oi : items) {
            map.put(oi.id(), oi);
        }
        return map;
    }

    private static ParcelDimensionsCm resolveParcelDimensions(
            List<ShipmentItem> shipmentItems,
            Map<UUID, OrderItem> itemMap,
            Map<UUID, VariantLogistics> logisticsMap,
            CreateShiprocketShipmentRequest overrides) {
        BigDecimal maxLen = DEFAULT_DIM_CM;
        BigDecimal maxBreadth = DEFAULT_DIM_CM;
        BigDecimal sumHeight = BigDecimal.ZERO;
        boolean foundCatalogDim = false;
        for (ShipmentItem si : shipmentItems) {
            OrderItem oi = itemMap.get(si.orderItemId());
            VariantLogistics log = oi == null ? null : logisticsMap.get(oi.variantId());
            if (hasCatalogDimensions(log)) {
                foundCatalogDim = true;
                maxLen = maxLen.max(log.lengthCm());
                maxBreadth = maxBreadth.max(log.breadthCm());
                sumHeight = sumHeight.add(log.heightCm().multiply(BigDecimal.valueOf(si.quantity())));
            }
        }
        BigDecimal l = pickDim(overrides != null ? overrides.lengthCm() : null, maxLen);
        BigDecimal b = pickDim(overrides != null ? overrides.breadthCm() : null, maxBreadth);
        BigDecimal h = pickDim(
                overrides != null ? overrides.heightCm() : null, foundCatalogDim ? sumHeight : DEFAULT_HEIGHT_CM);
        return new ParcelDimensionsCm(l.max(MIN_DIM_CM), b.max(MIN_DIM_CM), h.max(MIN_DIM_CM));
    }

    private static boolean hasCatalogDimensions(VariantLogistics log) {
        return log != null && log.lengthCm() != null && log.breadthCm() != null && log.heightCm() != null;
    }

    private static BigDecimal pickDim(BigDecimal override, BigDecimal computed) {
        return override != null ? override : computed;
    }

    private static JsonNode readJson(JsonMapper mapper, String raw) {
        try {
            return mapper.readTree(raw);
        } catch (Exception ex) {
            return mapper.createObjectNode();
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        String val = node.get(field).asString();
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    private static String[] splitFirstAndLast(String fullName) {
        String trimmed = fullName.trim();
        int idx = trimmed.indexOf(' ');
        if (idx <= 0) {
            return new String[] {trimmed, ""};
        }
        return new String[] {
            trimmed.substring(0, idx).trim(), trimmed.substring(idx + 1).trim()
        };
    }

    private static String resolveCountryName(String code) {
        if (code == null || code.isBlank() || "IN".equalsIgnoreCase(code)) {
            return "India";
        }
        return code;
    }

    private static String normalizePhone10(String rawPhone) {
        String digits = rawPhone.replaceAll("[^0-9]", "");
        if (digits.length() > 10) {
            return digits.substring(digits.length() - 10);
        }
        return digits.length() == 10 ? digits : "9999999999";
    }

    private record ParcelDimensionsCm(BigDecimal lengthCm, BigDecimal breadthCm, BigDecimal heightCm) {}
}
