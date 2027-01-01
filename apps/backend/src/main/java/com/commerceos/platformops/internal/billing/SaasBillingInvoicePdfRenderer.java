package com.commerceos.platformops.internal.billing;

import com.commerceos.platformops.internal.billing.BillingInvoiceJdbcRepository.BillingInvoiceRecord;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;

/**
 * Deterministic Apache PDFBox 3.x A4 renderer for CommerceOS B2B SaaS subscription invoices.
 * Explicitly labels provisional GST documents pending CA/legal review (R-05). Isolated inside
 * {@code platformops.internal.billing} without introducing cross-module dependency on {@code orders}.
 */
@Component
public class SaasBillingInvoicePdfRenderer {

    private static final String FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final float MARGIN = 44f;
    private static final DateTimeFormatter IST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'IST'").withZone(ZoneId.of("Asia/Kolkata"));

    public byte[] render(BillingInvoiceRecord invoice) {
        Objects.requireNonNull(invoice, "invoice must not be null");
        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDType0Font font = loadFont(doc);
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                float y = 785f;
                y = writeLine(cs, font, 16f, y, "CommerceOS SaaS Subscription Invoice");
                if (invoice.gstProvisional()) {
                    y = writeLine(
                            cs, font, 9f, y - 4f, "PROVISIONAL DOCUMENT - PENDING CA/GST STATUTORY REVIEW (R-05)");
                }
                y = writeLine(cs, font, 10f, y - 14f, "Invoice Number: " + invoice.invoiceNumber());
                y = writeLine(cs, font, 10f, y, "Issued At: " + IST_FMT.format(invoice.issuedAt()));
                y = writeLine(cs, font, 10f, y, "Status: " + invoice.state());
                y = writeLine(
                        cs,
                        font,
                        10f,
                        y - 8f,
                        "Supplier: " + nonBlankOr(invoice.sellerLegalName(), "Unconfigured (Provisional)"));
                y = writeLine(
                        cs, font, 10f, y, "Supplier GSTIN: " + nonBlankOr(invoice.sellerGstin(), "Not Configured"));
                y = writeLine(cs, font, 10f, y - 8f, "Bill To: " + invoice.merchantLegalName());
                y = writeLine(
                        cs, font, 10f, y, "Customer GSTIN: " + nonBlankOr(invoice.merchantGstin(), "Not Provided"));
                y = writeLine(
                        cs, font, 10f, y, "Place of Supply: " + nonBlankOr(invoice.placeOfSupply(), "Unconfigured"));
                y = writeLine(cs, font, 10f, y, "Supply Type: " + invoice.supplyType());
                y = writeLine(
                        cs,
                        font,
                        10f,
                        y - 10f,
                        "Plan: " + invoice.planCode() + " v" + invoice.planVersion() + " (" + invoice.billingInterval()
                                + ")");
                y = writeLine(
                        cs,
                        font,
                        10f,
                        y,
                        "Billing Period: " + IST_FMT.format(invoice.periodStart()) + " to "
                                + IST_FMT.format(invoice.periodEnd()));
                if (invoice.sacCode() != null && !invoice.sacCode().isBlank()) {
                    y = writeLine(cs, font, 10f, y, "SAC: " + invoice.sacCode());
                }
                y = writeLine(cs, font, 10f, y - 12f, "Base Amount: " + formatInr(invoice.baseAmountPaise()));
                y = writeLine(cs, font, 10f, y, "CGST: " + formatInr(invoice.cgstPaise()));
                y = writeLine(cs, font, 10f, y, "SGST: " + formatInr(invoice.sgstPaise()));
                y = writeLine(cs, font, 10f, y, "IGST: " + formatInr(invoice.igstPaise()));
                y = writeLine(cs, font, 12f, y - 6f, "Total Paid: " + formatInr(invoice.totalAmountPaise()));
                writeLine(
                        cs,
                        font,
                        9f,
                        y - 16f,
                        "External Payment Ref: "
                                + nonBlankOr(invoice.providerPaymentId(), invoice.externalInvoiceId()));
            }
            doc.save(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed rendering SaaS billing invoice PDF", ex);
        }
    }

    private static PDType0Font loadFont(PDDocument doc) throws IOException {
        try (InputStream in = SaasBillingInvoicePdfRenderer.class.getResourceAsStream(FONT_RESOURCE)) {
            if (in == null) {
                throw new IOException("Bundled PDFBox LiberationSans font resource missing");
            }
            return PDType0Font.load(doc, in, true);
        }
    }

    private static float writeLine(PDPageContentStream cs, PDType0Font font, float size, float y, String text)
            throws IOException {
        String safe = text.replace('\r', ' ').replace('\n', ' ');
        cs.beginText();
        cs.setFont(font, size);
        cs.newLineAtOffset(MARGIN, y);
        cs.showText(safe);
        cs.endText();
        return y - (size + 6f);
    }

    private static String formatInr(long paise) {
        long rupees = paise / 100L;
        long rem = Math.abs(paise % 100L);
        return String.format(Locale.ROOT, "INR %d.%02d", rupees, rem);
    }

    private static String nonBlankOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
