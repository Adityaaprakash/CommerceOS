package com.commerceos.platformops.internal.notification;

import com.commerceos.shared.outbox.OutboxHandlingException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Pure, injection-safe transactional email renderer producing both HTML and plain-text variants
 * with strict HTML entity escaping, exact integer-paise formatting, CR/LF header stripping, and
 * trusted storefront URLs. Never uses dynamic code execution or exposes internal credentials/URLs.
 */
@Component
public class TransactionalEmailTemplateRenderer {

    private static final int SUPPORTED_TEMPLATE_VERSION = 1;
    private static final Locale INDIA_LOCALE = Locale.forLanguageTag("en-IN");

    private static final Map<NotificationTemplateKey, CopySpec> COPY_SPECS = buildCopySpecs();

    public RenderedEmail render(NotificationTemplateKey templateKey, int templateVersion, TemplateModel model) {
        Objects.requireNonNull(templateKey, "templateKey must not be null");
        Objects.requireNonNull(model, "model must not be null");
        if (templateVersion != SUPPORTED_TEMPLATE_VERSION) {
            throw new OutboxHandlingException(
                    "UNSUPPORTED_TEMPLATE_VERSION",
                    "Unsupported notification template version: " + templateVersion,
                    true);
        }

        CopySpec copy = COPY_SPECS.get(templateKey);
        if (copy == null) {
            throw new OutboxHandlingException(
                    "UNSUPPORTED_TEMPLATE_KEY", "Unsupported template key: " + templateKey, true);
        }

        String storeName = nonBlankOrDefault(model.merchantDisplayName(), "Store");
        String orderRef = nonBlankOrDefault(model.orderDisplayNumber(), "Order");
        String subject = sanitizeHeaderText(resolveSubject(copy, storeName, orderRef, model));
        String headline = resolveToken(copy.headlinePattern(), orderRef, model);
        String summary = resolveSummary(templateKey, copy, model);

        StringBuilder text = new StringBuilder(512);
        text.append(storeName).append("\n\n");
        text.append("Hello ")
                .append(nonBlankOrDefault(model.recipientName(), "Customer"))
                .append(",\n\n");
        text.append(headline).append("\n\n");
        text.append(summary).append("\n");
        appendTextDetails(text, templateKey, model);
        if (model.trustedTrackUrl() != null) {
            text.append("\nTrack your order: ").append(model.trustedTrackUrl()).append("\n");
        }
        appendTextSupportFooter(text, storeName, model.merchantSupportEmail(), model.merchantSupportPhone());

        String html = buildHtmlDocument(storeName, headline, summary, templateKey, model);
        return new RenderedEmail(templateKey.key(), templateVersion, subject, text.toString(), html);
    }

    private static String resolveSubject(CopySpec copy, String storeName, String orderRef, TemplateModel model) {
        String cnNum = nonBlankOrDefault(model.documentNumber(), "Credit Note");
        return copy.subjectPattern()
                .replace("{store}", storeName)
                .replace("{order}", orderRef)
                .replace("{doc}", cnNum);
    }

    private static String resolveToken(String pattern, String orderRef, TemplateModel model) {
        return pattern.replace("{order}", orderRef)
                .replace("{doc}", nonBlankOrDefault(model.documentNumber(), "Credit Note"));
    }

    private static String resolveSummary(NotificationTemplateKey key, CopySpec copy, TemplateModel model) {
        if (key == NotificationTemplateKey.ORDER_CONFIRMED) {
            return "Payment method: "
                    + nonBlankOrDefault(model.paymentMethod(), "PREPAID")
                    + ". Order total: "
                    + formatInrPaise(model.amountPaise())
                    + ".";
        }
        if (key == NotificationTemplateKey.SHIPMENT_DISPATCHED) {
            String carrier = nonBlankOrDefault(model.carrier(), "Courier");
            String tracking = model.trackingNumber() != null ? " (AWB: " + model.trackingNumber() + ")" : "";
            return "Dispatched via " + carrier + tracking + ".";
        }
        if (key == NotificationTemplateKey.EXCHANGE_CONFIRMED) {
            String replacement = model.replacementOrderDisplayNumber() != null
                    ? " Replacement order: " + model.replacementOrderDisplayNumber() + "."
                    : "";
            return copy.defaultSummary() + replacement;
        }
        if (key == NotificationTemplateKey.REFUND_INITIATED
                || key == NotificationTemplateKey.REFUND_COMPLETED
                || key == NotificationTemplateKey.REFUND_FAILED) {
            return "Refund amount: "
                    + formatInrPaise(model.amountPaise())
                    + ". Channel: "
                    + nonBlankOrDefault(model.paymentMethod(), "ORIGINAL_PAYMENT_METHOD")
                    + ".";
        }
        if (key == NotificationTemplateKey.CREDIT_NOTE_ISSUED) {
            return "Credit note "
                    + nonBlankOrDefault(model.documentNumber(), "")
                    + " for "
                    + formatInrPaise(model.amountPaise())
                    + " has been generated and can be downloaded from your order portal.";
        }
        return model.statusDetail() != null && !model.statusDetail().isBlank()
                ? model.statusDetail().trim()
                : copy.defaultSummary();
    }

    private static void appendTextDetails(StringBuilder sb, NotificationTemplateKey key, TemplateModel model) {
        if (model.items() != null && !model.items().isEmpty()) {
            sb.append("\nItems:\n");
            for (TemplateLineItem item : model.items()) {
                sb.append("- ")
                        .append(item.title())
                        .append(" x")
                        .append(item.quantity())
                        .append(" (")
                        .append(formatInrPaise(item.lineTotalPaise()))
                        .append(")\n");
            }
        }
        if (model.amountPaise() != null && copyShowsTotal(key)) {
            sb.append("\nTotal: ").append(formatInrPaise(model.amountPaise())).append("\n");
        }
    }

    private static boolean copyShowsTotal(NotificationTemplateKey key) {
        return key == NotificationTemplateKey.ORDER_CONFIRMED
                || key == NotificationTemplateKey.REFUND_COMPLETED
                || key == NotificationTemplateKey.CREDIT_NOTE_ISSUED;
    }

    private static void appendTextSupportFooter(
            StringBuilder sb, String storeName, String supportEmail, String supportPhone) {
        sb.append("\n--\n").append(storeName);
        if (supportEmail != null && !supportEmail.isBlank()) {
            sb.append("\nSupport: ").append(supportEmail);
        }
        if (supportPhone != null && !supportPhone.isBlank()) {
            sb.append(" | Phone: ").append(supportPhone);
        }
        sb.append("\n");
    }

    private static String buildHtmlDocument(
            String storeName, String headline, String summary, NotificationTemplateKey key, TemplateModel model) {
        StringBuilder html = new StringBuilder(1024);
        html.append("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"UTF-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\">")
                .append("<title>")
                .append(escapeHtml(storeName))
                .append("</title></head>")
                .append(
                        "<body style=\"margin:0;padding:24px;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,sans-serif;background:#f8fafc;color:#0f172a;\">")
                .append(
                        "<div style=\"max-width:600px;margin:0 auto;background:#ffffff;border:1px solid #e2e8f0;border-radius:8px;padding:24px;\">")
                .append("<p style=\"margin:0 0 8px 0;font-size:13px;color:#475569;font-weight:600;\">")
                .append(escapeHtml(storeName))
                .append("</p>")
                .append("<h1 style=\"margin:0 0 16px 0;font-size:20px;line-height:1.3;\">")
                .append(escapeHtml(headline))
                .append("</h1>")
                .append("<p style=\"margin:0 0 16px 0;font-size:15px;line-height:1.5;\">Hello ")
                .append(escapeHtml(nonBlankOrDefault(model.recipientName(), "Customer")))
                .append(",</p>")
                .append("<p style=\"margin:0 0 16px 0;font-size:15px;line-height:1.5;\">")
                .append(escapeHtml(summary))
                .append("</p>");

        appendHtmlItems(html, model);
        if (model.trustedTrackUrl() != null) {
            html.append("<p style=\"margin:20px 0;\">")
                    .append("<a href=\"")
                    .append(escapeHtmlUrl(model.trustedTrackUrl()))
                    .append(
                            "\" style=\"display:inline-block;padding:10px 18px;background:#0f172a;color:#ffffff;text-decoration:none;border-radius:6px;font-size:14px;\">")
                    .append("View Order Details")
                    .append("</a></p>");
        }
        appendHtmlFooter(html, storeName, model.merchantSupportEmail(), model.merchantSupportPhone(), key);
        html.append("</div></body></html>");
        return html.toString();
    }

    private static void appendHtmlItems(StringBuilder html, TemplateModel model) {
        if (model.items() == null || model.items().isEmpty()) {
            return;
        }
        html.append("<table style=\"width:100%;border-collapse:collapse;margin:16px 0;font-size:14px;\">");
        for (TemplateLineItem item : model.items()) {
            html.append("<tr><td style=\"padding:8px 0;border-bottom:1px solid #e2e8f0;\">")
                    .append(escapeHtml(item.title()))
                    .append(" &times; ")
                    .append(item.quantity())
                    .append("</td><td style=\"padding:8px 0;border-bottom:1px solid #e2e8f0;text-align:right;\">")
                    .append(escapeHtml(formatInrPaise(item.lineTotalPaise())))
                    .append("</td></tr>");
        }
        html.append("</table>");
    }

    private static void appendHtmlFooter(
            StringBuilder html,
            String storeName,
            String supportEmail,
            String supportPhone,
            NotificationTemplateKey key) {
        html.append("<hr style=\"border:none;border-top:1px solid #e2e8f0;margin:24px 0 12px 0;\">")
                .append("<p style=\"margin:0;font-size:12px;color:#64748b;\">")
                .append(escapeHtml(storeName))
                .append(" &middot; Notification template ")
                .append(escapeHtml(key.key()));
        if (supportEmail != null && !supportEmail.isBlank()) {
            html.append(" &middot; Support: ").append(escapeHtml(supportEmail));
        }
        if (supportPhone != null && !supportPhone.isBlank()) {
            html.append(" &middot; ").append(escapeHtml(supportPhone));
        }
        html.append("</p>");
    }

    static String formatInrPaise(Long amountPaise) {
        long safe = amountPaise == null ? 0L : Math.max(0L, amountPaise);
        BigDecimal rupees = BigDecimal.valueOf(safe, 2);
        NumberFormat format = NumberFormat.getNumberInstance(INDIA_LOCALE);
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(2);
        return "INR " + format.format(rupees.setScale(2, RoundingMode.HALF_UP));
    }

    static String escapeHtml(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#x27;");
                case '/' -> out.append("&#x2F;");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    static String escapeHtmlUrl(String url) {
        if (url == null || !url.startsWith("https://")) {
            return "#";
        }
        StringBuilder out = new StringBuilder(url.length() + 8);
        for (int i = 0; i < url.length(); i++) {
            char ch = url.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#x27;");
                default -> {
                    if (!Character.isISOControl(ch) && !Character.isWhitespace(ch)) {
                        out.append(ch);
                    }
                }
            }
        }
        return out.toString();
    }

    static String sanitizeHeaderText(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch != '\r' && ch != '\n' && ch != '\0' && !Character.isISOControl(ch)) {
                out.append(ch);
            }
        }
        String trimmed = out.toString().trim();
        return trimmed.length() > 200 ? trimmed.substring(0, 200) : trimmed;
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static Map<NotificationTemplateKey, CopySpec> buildCopySpecs() {
        EnumMap<NotificationTemplateKey, CopySpec> specs = new EnumMap<>(NotificationTemplateKey.class);
        specs.put(
                NotificationTemplateKey.ORDER_CONFIRMED,
                new CopySpec("{store}: Order {order} confirmed", "Your order {order} is confirmed.", ""));
        specs.put(
                NotificationTemplateKey.CANCELLATION_REQUESTED,
                new CopySpec(
                        "{store}: Cancellation request received for {order}",
                        "We received your cancellation request for order {order}.",
                        "Your order cancellation status has been updated."));
        specs.put(
                NotificationTemplateKey.CANCELLATION_CONFIRMED,
                new CopySpec(
                        "{store}: Cancellation confirmed for {order}",
                        "Your cancellation for order {order} has been confirmed.",
                        "Your order cancellation has been applied."));
        specs.put(
                NotificationTemplateKey.CANCELLATION_REJECTED,
                new CopySpec(
                        "{store}: Cancellation request update for {order}",
                        "Update on your cancellation request for order {order}.",
                        "Your order cancellation status has been updated."));
        specs.put(
                NotificationTemplateKey.SHIPMENT_DISPATCHED,
                new CopySpec(
                        "{store}: Shipment dispatched for {order}",
                        "Your items from order {order} have been dispatched.",
                        ""));
        specs.put(
                NotificationTemplateKey.SHIPMENT_DELIVERED,
                new CopySpec(
                        "{store}: Shipment delivered for {order}",
                        "Your shipment for order {order} has been delivered.",
                        "Thank you for shopping with us. Your shipment was marked delivered."));
        specs.put(
                NotificationTemplateKey.SHIPMENT_DELIVERY_EXCEPTION,
                new CopySpec(
                        "{store}: Delivery exception update for {order}",
                        "A delivery exception occurred for order {order}.",
                        "Please review your order tracking details or contact store support."));
        specs.put(
                NotificationTemplateKey.SHIPMENT_RTO_INITIATED,
                new CopySpec(
                        "{store}: Return-to-origin initiated for {order}",
                        "Your shipment for order {order} is returning to origin.",
                        "Your shipment is returning to origin. Please contact store support for details."));
        specs.put(
                NotificationTemplateKey.RETURN_REQUESTED,
                new CopySpec(
                        "{store}: Return request received for {order}",
                        "We received your return request for order {order}.",
                        "Your return status has been updated."));
        specs.put(
                NotificationTemplateKey.RETURN_APPROVED,
                new CopySpec(
                        "{store}: Return request approved for {order}",
                        "Your return request for order {order} has been approved.",
                        "Your return request has been approved."));
        specs.put(
                NotificationTemplateKey.RETURN_REJECTED,
                new CopySpec(
                        "{store}: Return request update for {order}",
                        "Update on your return request for order {order}.",
                        "Your return request status has been updated."));
        specs.put(
                NotificationTemplateKey.RETURN_RECEIVED,
                new CopySpec(
                        "{store}: Returned package received for {order}",
                        "We physically received your returned parcel for order {order}.",
                        "Your returned package was received by the merchant."));
        specs.put(
                NotificationTemplateKey.RETURN_INSPECTED,
                new CopySpec(
                        "{store}: Return inspection completed for {order}",
                        "Inspection completed for your return on order {order}.",
                        "Inspection completed for your return request."));
        specs.put(
                NotificationTemplateKey.EXCHANGE_CONFIRMED,
                new CopySpec(
                        "{store}: Exchange confirmed for {order}",
                        "Your exchange for order {order} is confirmed.",
                        "Your replacement order has been reserved and confirmed."));
        specs.put(
                NotificationTemplateKey.EXCHANGE_STOCK_UNAVAILABLE_FALLBACK,
                new CopySpec(
                        "{store}: Exchange unavailable for {order} - refund initiated",
                        "Replacement stock was unavailable for order {order}; a refund obligation is ready.",
                        "Requested replacement stock was out of stock. Store support or automated settlement will process your refund."));
        specs.put(
                NotificationTemplateKey.REFUND_INITIATED,
                new CopySpec(
                        "{store}: Refund initiated for {order}", "A refund for order {order} has been initiated.", ""));
        specs.put(
                NotificationTemplateKey.REFUND_COMPLETED,
                new CopySpec(
                        "{store}: Refund completed for {order}",
                        "Your refund for order {order} has been processed.",
                        ""));
        specs.put(
                NotificationTemplateKey.REFUND_FAILED,
                new CopySpec(
                        "{store}: Refund update required for {order}",
                        "A refund attempt for order {order} could not complete automatically.",
                        ""));
        specs.put(
                NotificationTemplateKey.CREDIT_NOTE_ISSUED,
                new CopySpec(
                        "{store}: Credit note {doc} issued for {order}",
                        "A credit note has been issued for order {order}.",
                        ""));
        return Map.copyOf(specs);
    }

    private record CopySpec(String subjectPattern, String headlinePattern, String defaultSummary) {}

    public record TemplateLineItem(String title, int quantity, long lineTotalPaise) {}

    public record TemplateModel(
            String merchantDisplayName,
            String merchantSupportEmail,
            String merchantSupportPhone,
            String recipientName,
            String orderDisplayNumber,
            String replacementOrderDisplayNumber,
            Long amountPaise,
            String paymentMethod,
            String carrier,
            String trackingNumber,
            String documentNumber,
            String statusDetail,
            String trustedTrackUrl,
            List<TemplateLineItem> items) {}

    public record RenderedEmail(
            String templateKey, int templateVersion, String subject, String textBody, String htmlBody) {}
}
