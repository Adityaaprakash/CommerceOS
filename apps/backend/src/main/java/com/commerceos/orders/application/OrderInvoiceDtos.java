package com.commerceos.orders.application;

import com.commerceos.orders.domain.InvoiceDocumentKind;
import com.commerceos.orders.domain.InvoicePdfStatus;
import com.commerceos.orders.domain.InvoiceType;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Public API response DTOs for immutable financial invoices and private PDF downloads. */
public final class OrderInvoiceDtos {

    private OrderInvoiceDtos() {}

    @Schema(description = "Immutable dispatched order invoice with itemized tax breakdown and signed PDF download")
    public record OrderInvoiceResponse(
            UUID id,
            UUID orderId,
            String orderDisplayNumber,
            UUID shipmentId,
            InvoiceType type,
            InvoiceDocumentKind documentKind,
            UUID originalInvoiceId,
            String fiscalSeries,
            String invoiceNumber,
            String currency,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise,
            Instant issuedAt,
            InvoicePdfStatus pdfStatus,
            String pdfSha256,
            Long pdfSizeBytes,
            String downloadUrl,
            Instant downloadUrlExpiresAt,
            InvoiceSellerSnapshot seller,
            InvoicePartySnapshot billingAddress,
            InvoicePartySnapshot shippingAddress,
            String placeOfSupplyStateCode,
            String supplyType,
            List<OrderInvoiceItemResponse> items) {}

    @Schema(description = "List wrapper for all invoices issued across partial or full order shipments")
    public record OrderInvoiceListResponse(UUID orderId, String orderDisplayNumber, List<OrderInvoiceResponse> items) {}

    @Schema(description = "Line-item GST and commercial breakdown inside an invoice")
    public record OrderInvoiceItemResponse(
            UUID id,
            UUID orderItemId,
            int quantity,
            String sku,
            String title,
            String hsnCode,
            String taxClass,
            int gstRateBps,
            long subtotalPaise,
            long discountPaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long lineTotalPaise) {}

    public record InvoiceSellerSnapshot(
            String legalName,
            String gstRegistrationType,
            String gstin,
            String registeredStateCode,
            String originLocationCode,
            String originAddressLine1,
            String originAddressLine2,
            String originCity,
            String originStateCode,
            String originPostalCode,
            String originCountryCode,
            String supportEmail,
            String supportPhone) {}

    public record InvoicePartySnapshot(
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country) {}
}
