package com.commerceos.orders.application;

import com.commerceos.orders.application.OrderInvoiceDtos.InvoicePartySnapshot;
import com.commerceos.orders.application.OrderInvoiceDtos.InvoiceSellerSnapshot;
import com.commerceos.orders.domain.Invoice;
import com.commerceos.orders.domain.InvoiceItem;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic Apache PDFBox 3.0.8 A4 invoice document renderer supporting multi-page line tables,
 * INR paise formatting, seller/GST snapshots, and safe Unicode glyph sanitization.
 */
@Component
public class InvoicePdfRenderer {

    private static final String FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final float MARGIN = 40f;
    private static final float BOTTOM_MARGIN = 52f;
    private static final float PAGE_TOP_Y = 800f;
    private static final float LINE_HEIGHT = 13f;
    private static final DateTimeFormatter IST_DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'IST'").withZone(ZoneId.of("Asia/Kolkata"));

    private final JsonMapper jsonMapper;

    public InvoicePdfRenderer(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public byte[] render(Invoice invoice, List<InvoiceItem> items) {
        Objects.requireNonNull(invoice, "invoice must not be null");
        Objects.requireNonNull(items, "items must not be null");

        JsonNode snap = parseSnapshot(invoice.snapshotJson());
        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDType0Font font = loadUnicodeFont(doc);
            String moneyPrefix = resolveCurrencyPrefix(font);
            PageWriter writer = new PageWriter(doc, font);
            try {
                renderHeaderSection(writer, invoice, snap);
                renderLineItemsTable(writer, invoice, items, moneyPrefix);
                renderTotalsSummary(writer, invoice, moneyPrefix);
            } finally {
                writer.close();
            }
            doc.save(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed rendering invoice PDF document", ex);
        }
    }

    private void renderHeaderSection(PageWriter writer, Invoice invoice, JsonNode snap) throws IOException {
        InvoiceSellerSnapshot seller = jsonMapper.convertValue(snap.path("seller"), InvoiceSellerSnapshot.class);
        InvoicePartySnapshot billing = jsonMapper.convertValue(snap.path("billingAddress"), InvoicePartySnapshot.class);
        InvoicePartySnapshot shipping =
                jsonMapper.convertValue(snap.path("shippingAddress"), InvoicePartySnapshot.class);
        String orderDisplayNumber = snap.path("orderDisplayNumber").asString("");
        String carrier = snap.path("carrier").asString("");
        String trackingNumber = snap.path("trackingNumber").asString("");
        String placeOfSupply = snap.path("placeOfSupplyStateCode").asString("");
        String supplyType = snap.path("supplyType").asString("");

        writer.writeLine(invoice.documentKind().title(), 15f);
        if (invoice.type() == com.commerceos.orders.domain.InvoiceType.CREDIT_NOTE) {
            String origNo = snap.path("originalInvoiceNumber").asString("");
            String refundRef = snap.path("refundId").asString("");
            String reason = snap.path("reasonCode").asString("");
            writer.writeLine(
                    "Credit Note No: "
                            + invoice.invoiceNumber()
                            + "   |   Issued: "
                            + formatInstant(invoice.issuedAt()),
                    9.5f);
            writer.writeLine(
                    "Original Invoice: "
                            + (origNo.isBlank() ? String.valueOf(invoice.originalInvoiceId()) : origNo)
                            + "   |   Order: "
                            + orderDisplayNumber
                            + optionalSuffix("   |   Refund: ", refundRef, ""),
                    9f);
            if (!reason.isBlank()) {
                writer.writeLine("Reason: " + reason, 8.5f);
            }
        } else {
            writer.writeLine(
                    "Invoice No: " + invoice.invoiceNumber() + "   |   Issued: " + formatInstant(invoice.issuedAt()),
                    9.5f);
            writer.writeLine(
                    "Order: "
                            + orderDisplayNumber
                            + "   |   Shipment: "
                            + invoice.shipmentId()
                            + optionalSuffix(" (", carrier, ")")
                            + optionalSuffix(" AWB ", trackingNumber, ""),
                    9f);
        }
        writer.advance(4f);
        writer.drawHorizontalRule();
        renderSellerAndPartyDetails(writer, seller, shipping, billing, placeOfSupply, supplyType);
        writer.advance(5f);
        writer.drawHorizontalRule();
    }

    private static void renderSellerAndPartyDetails(
            PageWriter writer,
            InvoiceSellerSnapshot seller,
            InvoicePartySnapshot shipping,
            InvoicePartySnapshot billing,
            String placeOfSupply,
            String supplyType)
            throws IOException {
        boolean hasGstin = seller.gstin() != null && !seller.gstin().isBlank();
        String regLine =
                hasGstin ? "   |   GSTIN: " + seller.gstin() : "   |   Reg: " + safeText(seller.gstRegistrationType());
        writer.writeLine("Seller: " + safeText(seller.legalName()) + regLine, 9f);
        writer.writeLine("Origin: " + formatSellerOrigin(seller), 8.5f);
        if (seller.supportEmail() != null && !seller.supportEmail().isBlank()) {
            writer.writeLine(
                    "Support: " + seller.supportEmail() + optionalSuffix(" / ", seller.supportPhone(), ""), 8.5f);
        }
        writer.advance(3f);
        writer.writeLine("Bill To / Ship To: " + formatParty(shipping != null ? shipping : billing), 9f);
        writer.writeLine(
                "Place of Supply: "
                        + (placeOfSupply.isBlank() ? "-" : placeOfSupply)
                        + optionalSuffix("   |   Supply Type: ", supplyType, ""),
                8.5f);
    }

    private static void renderLineItemsTable(
            PageWriter writer, Invoice invoice, List<InvoiceItem> items, String moneyPrefix) throws IOException {
        writeTableHeader(writer);
        int idx = 1;
        for (InvoiceItem item : items) {
            if (writer.remainingHeight() < 34f) {
                writer.newPage();
                writer.writeLine(invoice.documentKind().title() + " - " + invoice.invoiceNumber() + " (cont.)", 10.5f);
                writer.drawHorizontalRule();
                writeTableHeader(writer);
            }
            String desc = truncate(item.titleSnapshot(), 30);
            String sku = truncate(item.skuSnapshot(), 14);
            String hsn = item.hsnCode() == null || item.hsnCode().isBlank() ? "-" : item.hsnCode();
            String rowLine = String.format(
                    Locale.ROOT,
                    "%2d. %-14s %-30s HSN:%-8s Qty:%-3d Taxbl:%-10s GST:%2d.%02d%% Tax:%-9s Total:%s",
                    idx++,
                    sku,
                    desc,
                    hsn,
                    item.quantity(),
                    formatMoney(moneyPrefix, item.taxablePaise()),
                    item.gstRateBps() / 100,
                    item.gstRateBps() % 100,
                    formatMoney(moneyPrefix, item.taxPaise()),
                    formatMoney(moneyPrefix, item.lineTotalPaise()));
            writer.writeLine(rowLine, 7.6f);
        }
    }

    private static void renderTotalsSummary(PageWriter writer, Invoice invoice, String moneyPrefix) throws IOException {
        if (writer.remainingHeight() < 95f) {
            writer.newPage();
            writer.writeLine(invoice.documentKind().title() + " - " + invoice.invoiceNumber() + " (Summary)", 10.5f);
            writer.drawHorizontalRule();
        }
        writer.advance(4f);
        writer.drawHorizontalRule();
        writer.writeLine("Subtotal (Items): " + formatMoney(moneyPrefix, invoice.subtotalPaise()), 9f);
        if (invoice.discountPaise() > 0) {
            writer.writeLine("Item Discounts: -" + formatMoney(moneyPrefix, invoice.discountPaise()), 9f);
        }
        if (invoice.shippingPaise() > 0 || invoice.shippingDiscountPaise() > 0) {
            long netShip = Math.max(0L, invoice.shippingPaise() - invoice.shippingDiscountPaise());
            writer.writeLine("Shipping (Net): " + formatMoney(moneyPrefix, netShip), 9f);
        }
        if (invoice.codFeePaise() > 0) {
            writer.writeLine("COD Fee: " + formatMoney(moneyPrefix, invoice.codFeePaise()), 9f);
        }
        writer.writeLine("Taxable Value: " + formatMoney(moneyPrefix, invoice.taxablePaise()), 9f);
        writer.writeLine(
                String.format(
                        Locale.ROOT,
                        "GST Breakdown -> CGST: %s | SGST: %s | UTGST: %s | IGST: %s",
                        formatMoney(moneyPrefix, invoice.cgstPaise()),
                        formatMoney(moneyPrefix, invoice.sgstPaise()),
                        formatMoney(moneyPrefix, invoice.utgstPaise()),
                        formatMoney(moneyPrefix, invoice.igstPaise())),
                8.5f);
        writer.writeLine("Total Tax: " + formatMoney(moneyPrefix, invoice.taxPaise()), 9f);
        writer.writeLine(
                "GRAND TOTAL (" + invoice.currency() + "): " + formatMoney(moneyPrefix, invoice.grandTotalPaise()),
                11f);
    }

    private static String optionalSuffix(String prefix, String value, String suffix) {
        return value == null || value.isBlank() ? "" : prefix + value + suffix;
    }

    private static void writeTableHeader(PageWriter writer) throws IOException {
        writer.writeLine(
                "#   SKU            Item Description               HSN          Qty  Taxable     GST%    Tax        Line Total",
                7.6f);
        writer.drawHorizontalRule();
    }

    private static PDType0Font loadUnicodeFont(PDDocument doc) throws IOException {
        try (InputStream stream = InvoicePdfRenderer.class.getResourceAsStream(FONT_RESOURCE)) {
            if (stream == null) {
                throw new IllegalStateException("Missing bundled Unicode PDF font resource: " + FONT_RESOURCE);
            }
            return PDType0Font.load(doc, stream);
        }
    }

    private static String resolveCurrencyPrefix(PDType0Font font) {
        try {
            if (font.hasGlyph(0x20B9)) {
                return "\u20B9";
            }
        } catch (IOException ignored) {
            // Fall back safely to ASCII INR prefix if glyph table lookup fails.
        }
        return "INR ";
    }

    private static String formatMoney(String prefix, long paise) {
        long major = paise / 100L;
        long minor = Math.abs(paise % 100L);
        return prefix + String.format(Locale.ROOT, "%d.%02d", major, minor);
    }

    private static String formatInstant(Instant instant) {
        return instant == null ? "-" : IST_DATE.format(instant) + " (" + instant + ")";
    }

    private static String formatSellerOrigin(InvoiceSellerSnapshot seller) {
        if (seller == null) {
            return "-";
        }
        return String.join(
                ", ",
                nonBlankOr(seller.originAddressLine1(), "-"),
                nonBlankOr(seller.originCity(), "-"),
                nonBlankOr(seller.originStateCode(), "-"),
                nonBlankOr(seller.originPostalCode(), "-"),
                nonBlankOr(seller.originCountryCode(), "IN"));
    }

    private static String formatParty(InvoicePartySnapshot party) {
        if (party == null) {
            return "-";
        }
        return String.join(
                ", ",
                nonBlankOr(party.recipientName(), "Recipient"),
                nonBlankOr(party.line1(), "-"),
                nonBlankOr(party.city(), "-"),
                nonBlankOr(party.stateCode(), "-"),
                nonBlankOr(party.postalCode(), "-"),
                nonBlankOr(party.country(), "IN"));
    }

    private JsonNode parseSnapshot(String json) {
        try {
            return jsonMapper.readTree(json);
        } catch (RuntimeException ex) {
            return jsonMapper.createObjectNode();
        }
    }

    private static String nonBlankOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String safeText(String value) {
        return value == null ? "" : value.trim();
    }

    private static String truncate(String value, int maxLen) {
        String clean = safeText(value);
        if (clean.length() <= maxLen) {
            return clean;
        }
        return clean.substring(0, Math.max(0, maxLen - 2)) + "..";
    }

    private static String sanitizeForFont(PDType0Font font, String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        int idx = 0;
        while (idx < raw.length()) {
            int cp = raw.codePointAt(idx);
            idx += Character.charCount(cp);
            if (cp == '\n' || cp == '\r' || cp == '\t') {
                sb.append(' ');
                continue;
            }
            if (cp < 0x20 || cp == 0x7F) {
                continue;
            }
            try {
                if (font.hasGlyph(cp)) {
                    sb.appendCodePoint(cp);
                } else {
                    sb.append('?');
                }
            } catch (IOException ex) {
                sb.append('?');
            }
        }
        return sb.toString();
    }

    private static final class PageWriter {
        private final PDDocument document;
        private final PDType0Font font;
        private PDPageContentStream stream;
        private float cursorY;

        private PageWriter(PDDocument document, PDType0Font font) throws IOException {
            this.document = document;
            this.font = font;
            newPage();
        }

        private void newPage() throws IOException {
            if (stream != null) {
                stream.close();
            }
            PDPage page = new PDPage(PDRectangle.A4);
            document.addPage(page);
            stream = new PDPageContentStream(document, page);
            cursorY = PAGE_TOP_Y;
        }

        private float remainingHeight() {
            return cursorY - BOTTOM_MARGIN;
        }

        private void advance(float delta) {
            cursorY -= delta;
        }

        private void drawHorizontalRule() throws IOException {
            stream.moveTo(MARGIN, cursorY + 4f);
            stream.lineTo(PDRectangle.A4.getWidth() - MARGIN, cursorY + 4f);
            stream.stroke();
            cursorY -= 8f;
        }

        private void writeLine(String text, float fontSize) throws IOException {
            if (cursorY < BOTTOM_MARGIN) {
                newPage();
            }
            String clean = sanitizeForFont(font, text);
            stream.beginText();
            stream.setFont(font, fontSize);
            stream.newLineAtOffset(MARGIN, cursorY);
            stream.showText(clean);
            stream.endText();
            cursorY -= LINE_HEIGHT;
        }

        private void close() throws IOException {
            if (stream != null) {
                stream.close();
            }
        }
    }
}
