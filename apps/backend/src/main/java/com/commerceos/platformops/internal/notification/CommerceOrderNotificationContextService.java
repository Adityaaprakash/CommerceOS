package com.commerceos.platformops.internal.notification;

import com.commerceos.orders.application.OrderReadService;
import com.commerceos.orders.application.OrderReadService.OrderDetailProjection;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.platformops.internal.notification.NotificationEventMappingPolicy.NotificationMappingDecision;
import com.commerceos.platformops.internal.notification.TransactionalEmailTemplateRenderer.TemplateLineItem;
import com.commerceos.platformops.internal.notification.TransactionalEmailTemplateRenderer.TemplateModel;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Hydrates read-only tenant-scoped merchant, customer, and order snapshot context needed for
 * transactional email rendering using {@link OrderReadService} and {@link TenantDirectory}.
 * Respects DPDP anonymization and builds customer tracking links solely from verified domains.
 */
@Service
public class CommerceOrderNotificationContextService {

    private final TenantDirectory tenantDirectory;
    private final OrderReadService orderReadService;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MerchantReplyToResolver replyToResolver;
    private final JsonMapper jsonMapper;

    public CommerceOrderNotificationContextService(
            TenantDirectory tenantDirectory,
            OrderReadService orderReadService,
            TenantTransactionExecutor tenantTxExecutor,
            MerchantReplyToResolver replyToResolver,
            JsonMapper jsonMapper) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.orderReadService = Objects.requireNonNull(orderReadService, "orderReadService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.replyToResolver = Objects.requireNonNull(replyToResolver, "replyToResolver must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public HydratedNotificationContext loadForCommerceEvent(
            UUID tenantId, NotificationMappingDecision decision, String verifiedFromAddress) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(decision, "decision must not be null");

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<PublicTenantProfile> profileOpt = tenantDirectory.findPublicTenantProfile(tenantId);
            String merchantName = profileOpt
                    .map(PublicTenantProfile::displayName)
                    .filter(s -> !s.isBlank())
                    .orElse("CommerceOS Store");
            String supportPhone =
                    profileOpt.map(PublicTenantProfile::supportPhone).orElse(null);
            MerchantReplyToResolver.ResolvedReplyTo replyTo =
                    replyToResolver.resolveForCurrentTenant(tenantId, verifiedFromAddress);

            UUID orderId = parseUuidOrNull(decision.orderId());
            if (orderId == null) {
                return HydratedNotificationContext.missingRecipient(
                        merchantName, replyTo.replyToAddress(), replyTo.replyToDomain());
            }

            OrderDetailProjection detail = orderReadService.getOrderDetail(tenantId, orderId);
            Order order = detail.order();
            if (order.testOrder()) {
                return HydratedNotificationContext.testOrder(
                        merchantName, replyTo.replyToAddress(), replyTo.replyToDomain());
            }
            if (order.anonymizedAt() != null) {
                return HydratedNotificationContext.anonymized(
                        merchantName, replyTo.replyToAddress(), replyTo.replyToDomain());
            }

            ContactInfo contact = parseContactSnapshot(order.contactSnapshotJson());
            if (contact.email() == null) {
                return HydratedNotificationContext.missingRecipient(
                        merchantName, replyTo.replyToAddress(), replyTo.replyToDomain());
            }

            String replacementDisplayNumber = loadReplacementDisplayNumber(tenantId, decision.payload());
            String trustedTrackUrl =
                    buildTrustedTrackUrl(tenantId, order.displayNumber().value());
            List<TemplateLineItem> items = toLineItems(detail.items());
            TemplateModel model = buildTemplateModel(
                    decision,
                    merchantName,
                    replyTo.replyToAddress(),
                    supportPhone,
                    contact.recipientName(),
                    order,
                    replacementDisplayNumber,
                    trustedTrackUrl,
                    items);

            return new HydratedNotificationContext(
                    true, false, false, contact.email(), replyTo.replyToAddress(), replyTo.replyToDomain(), model);
        });
    }

    private String loadReplacementDisplayNumber(UUID tenantId, JsonNode payload) {
        String replacementIdText = textOrNull(payload, "replacementOrderId");
        UUID replacementId = parseUuidOrNull(replacementIdText);
        if (replacementId == null) {
            return null;
        }
        return orderReadService
                .findById(tenantId, replacementId)
                .map(o -> o.displayNumber().value())
                .orElse(null);
    }

    private String buildTrustedTrackUrl(UUID tenantId, String displayNumber) {
        Optional<TenantDomainRecord> domain = tenantDirectory.findPrimaryVerifiedDomain(tenantId);
        if (domain.isEmpty() || domain.get().normalizedHost() == null) {
            return null;
        }
        String host = domain.get().normalizedHost().trim();
        if (host.isEmpty() || host.contains("/") || host.contains(":")) {
            return null;
        }
        return "https://" + host + "/track?order=" + URLEncoder.encode(displayNumber, StandardCharsets.UTF_8);
    }

    private TemplateModel buildTemplateModel(
            NotificationMappingDecision decision,
            String merchantName,
            String supportEmail,
            String supportPhone,
            String recipientName,
            Order order,
            String replacementDisplayNumber,
            String trustedTrackUrl,
            List<TemplateLineItem> items) {
        JsonNode payload = decision.payload();
        Long amountPaise = payloadLongOrNull(payload, "amountPaise");
        if (amountPaise == null) {
            amountPaise = payloadLongOrNull(payload, "grandTotalPaise");
        }
        if (amountPaise == null) {
            amountPaise = order.grandTotalPaise();
        }
        String paymentMethod = nonBlankOrNull(textOrNull(payload, "refundChannel")) != null
                ? textOrNull(payload, "refundChannel")
                : order.paymentMethod().name();

        return new TemplateModel(
                merchantName,
                supportEmail,
                supportPhone,
                recipientName,
                order.displayNumber().value(),
                replacementDisplayNumber,
                amountPaise,
                paymentMethod,
                textOrNull(payload, "carrier"),
                textOrNull(payload, "trackingNumber"),
                textOrNull(payload, "creditNoteNumber"),
                buildStatusDetail(decision.templateKey(), payload),
                trustedTrackUrl,
                items);
    }

    private static String buildStatusDetail(NotificationTemplateKey templateKey, JsonNode payload) {
        if (payload == null) {
            return null;
        }
        String status = textOrNull(payload, "status");
        String reason = textOrNull(payload, "reason");
        if (reason != null) {
            return reason;
        }
        if (templateKey == NotificationTemplateKey.RETURN_INSPECTED) {
            Integer restock = payloadIntOrNull(payload, "restockQuantity");
            Integer quarantine = payloadIntOrNull(payload, "quarantineQuantity");
            if (restock != null || quarantine != null) {
                return "Inspection result recorded (restockable: "
                        + (restock == null ? 0 : restock)
                        + ", quarantine: "
                        + (quarantine == null ? 0 : quarantine)
                        + ").";
            }
        }
        return status != null ? "Current status: " + status + "." : null;
    }

    private static List<TemplateLineItem> toLineItems(List<OrderItem> items) {
        if (items == null) {
            return List.of();
        }
        return items.stream()
                .map(i -> new TemplateLineItem(i.titleSnapshot(), i.orderedQty(), i.lineTotalPaise()))
                .toList();
    }

    private ContactInfo parseContactSnapshot(String json) {
        if (json == null || json.isBlank()) {
            return new ContactInfo(null, null);
        }
        try {
            JsonNode root = jsonMapper.readTree(json);
            String name = textOrNull(root, "recipientName");
            String email = textOrNull(root, "email");
            return new ContactInfo(name, email);
        } catch (RuntimeException ex) {
            return new ContactInfo(null, null);
        }
    }

    private static UUID parseUuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String val = node.get(field).asString();
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private static Long payloadLongOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode val = node.get(field);
        return val.canConvertToLong() ? val.asLong() : null;
    }

    private static Integer payloadIntOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode val = node.get(field);
        return val.canConvertToInt() ? val.asInt() : null;
    }

    private static String nonBlankOrNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private record ContactInfo(String recipientName, String email) {}

    public record HydratedNotificationContext(
            boolean eligibleForDelivery,
            boolean anonymized,
            boolean testOrder,
            String recipientEmail,
            String replyToAddress,
            String replyToDomain,
            TemplateModel templateModel) {

        static HydratedNotificationContext testOrder(String merchantName, String replyTo, String replyToDomain) {
            return new HydratedNotificationContext(false, false, true, null, replyTo, replyToDomain, null);
        }

        static HydratedNotificationContext anonymized(String merchantName, String replyTo, String replyToDomain) {
            return new HydratedNotificationContext(false, true, false, null, replyTo, replyToDomain, null);
        }

        static HydratedNotificationContext missingRecipient(String merchantName, String replyTo, String replyToDomain) {
            return new HydratedNotificationContext(false, false, false, null, replyTo, replyToDomain, null);
        }
    }
}
