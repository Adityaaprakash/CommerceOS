package com.commerceos.platformops.internal.exports;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.VariantSummary;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.InventoryExportRow;
import com.commerceos.orders.application.OrderAnalyticsReadService;
import com.commerceos.orders.application.OrderAnalyticsReadService.TaxDocumentLineSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.TaxDocumentSnapshot;
import com.commerceos.orders.domain.InvoiceType;
import com.commerceos.platformops.internal.analytics.AnalyticsAggregationCoordinator;
import com.commerceos.platformops.internal.analytics.AnalyticsProperties;
import com.commerceos.platformops.internal.analytics.AnalyticsTimezone;
import com.commerceos.platformops.internal.analytics.DailyMetricAggregationPolicy;
import com.commerceos.platformops.internal.analytics.DailyMetricRecord;
import com.commerceos.platformops.internal.analytics.DailyMetricsJdbcRepository;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.BoundedCsvWriter;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.CsvCell;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.SerializedCsvArtifact;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Generates bounded, PII-minimized, formula-safe CSV artifacts for authoritative {@code ME-12}
 * merchant export categories ({@code SALES}, {@code INVENTORY}, {@code TAX}) outside write locks.
 */
@Component
public class ExportCsvReportGenerator {

    private static final int PAGE_BATCH_SIZE = 200;
    private static final DateTimeFormatter ISO_INSTANT_FMT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    public static final List<String> SALES_HEADERS = List.of(
            "metric_day",
            "timezone",
            "currency",
            "definition_version",
            "eligible_order_count",
            "prepaid_order_count",
            "cod_order_count",
            "replacement_order_count",
            "cancelled_order_count",
            "refund_count",
            "units_sold",
            "gmv_paise",
            "gmv_inr",
            "gross_sales_paise",
            "gross_sales_inr",
            "discounts_paise",
            "discounts_inr",
            "merchandise_taxable_paise",
            "merchandise_taxable_inr",
            "shipping_paise",
            "shipping_inr",
            "cod_fee_paise",
            "cod_fee_inr",
            "tax_paise",
            "tax_inr",
            "captured_payment_paise",
            "captured_payment_inr",
            "cod_collected_paise",
            "cod_collected_inr",
            "successful_refund_paise",
            "successful_refund_inr",
            "recognized_product_refund_paise",
            "recognized_product_refund_inr",
            "cancelled_unrefunded_product_paise",
            "cancelled_unrefunded_product_inr",
            "net_sales_paise",
            "net_sales_inr",
            "source_event_count");

    public static final List<String> INVENTORY_HEADERS = List.of(
            "inventory_id",
            "location_code",
            "location_name",
            "location_active",
            "product_id",
            "product_title",
            "product_status",
            "variant_id",
            "sku",
            "variant_active",
            "on_hand",
            "reserved",
            "allocated",
            "available",
            "quarantine",
            "low_stock_threshold",
            "low_stock",
            "updated_at");

    public static final List<String> TAX_HEADERS = List.of(
            "reporting_date",
            "issued_at",
            "timezone",
            "document_type",
            "document_kind",
            "fiscal_series",
            "invoice_number",
            "original_invoice_number",
            "order_number",
            "seller_legal_name",
            "seller_gstin",
            "seller_state_code",
            "place_of_supply_state_code",
            "supply_type",
            "line_kind",
            "sku",
            "title",
            "hsn_code",
            "tax_class",
            "gst_rate_bps",
            "currency",
            "signed_quantity",
            "signed_taxable_paise",
            "signed_taxable_inr",
            "signed_cgst_paise",
            "signed_cgst_inr",
            "signed_sgst_paise",
            "signed_sgst_inr",
            "signed_utgst_paise",
            "signed_utgst_inr",
            "signed_igst_paise",
            "signed_igst_inr",
            "signed_tax_paise",
            "signed_tax_inr",
            "signed_total_paise",
            "signed_total_inr");

    private final AnalyticsAggregationCoordinator aggregationCoordinator;
    private final DailyMetricsJdbcRepository dailyMetricsRepository;
    private final AnalyticsProperties analyticsProperties;
    private final InventoryReadFacade inventoryReadFacade;
    private final CatalogReadFacade catalogReadFacade;
    private final OrderAnalyticsReadService orderAnalyticsReadService;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public ExportCsvReportGenerator(
            AnalyticsAggregationCoordinator aggregationCoordinator,
            DailyMetricsJdbcRepository dailyMetricsRepository,
            AnalyticsProperties analyticsProperties,
            InventoryReadFacade inventoryReadFacade,
            CatalogReadFacade catalogReadFacade,
            OrderAnalyticsReadService orderAnalyticsReadService,
            TenantTransactionExecutor tenantTxExecutor,
            JsonMapper jsonMapper) {
        this.aggregationCoordinator =
                Objects.requireNonNull(aggregationCoordinator, "aggregationCoordinator must not be null");
        this.dailyMetricsRepository =
                Objects.requireNonNull(dailyMetricsRepository, "dailyMetricsRepository must not be null");
        this.analyticsProperties = Objects.requireNonNull(analyticsProperties, "analyticsProperties must not be null");
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade, "inventoryReadFacade must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.orderAnalyticsReadService =
                Objects.requireNonNull(orderAnalyticsReadService, "orderAnalyticsReadService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public record GeneratedExportReport(SerializedCsvArtifact artifact, Long sourceWatermarkSeq, Instant snapshotAt) {}

    public GeneratedExportReport generate(ExportJobRecord job, Instant snapshotAt, int maxRows, long maxBytes) {
        Objects.requireNonNull(job, "job must not be null");
        Objects.requireNonNull(snapshotAt, "snapshotAt must not be null");
        return switch (job.type()) {
            case SALES -> generateSalesReport(job, snapshotAt, maxRows, maxBytes);
            case INVENTORY -> generateInventoryReport(job, snapshotAt, maxRows, maxBytes);
            case TAX -> generateTaxReport(job, snapshotAt, maxRows, maxBytes);
        };
    }

    private GeneratedExportReport generateSalesReport(
            ExportJobRecord job, Instant snapshotAt, int maxRows, long maxBytes) {
        if (analyticsProperties.aggregationEnabled()) {
            aggregationCoordinator.runForTenant(job.tenantId());
        }
        int definitionVersion = analyticsProperties.defaultDefinitionVersion();
        String currency = DailyMetricAggregationPolicy.DEFAULT_CURRENCY;
        LocalDate start = Objects.requireNonNull(job.rangeStartDate(), "SALES export requires rangeStartDate");
        LocalDate end = Objects.requireNonNull(job.rangeEndDate(), "SALES export requires rangeEndDate");

        record SalesSnapshot(List<DailyMetricRecord> rows, long watermarkSum) {}
        SalesSnapshot loaded = tenantTxExecutor.executeInTenantReadOnlyTransaction(job.tenantId(), () -> {
            List<DailyMetricRecord> rows = dailyMetricsRepository.findDailyMetrics(
                    job.tenantId(), job.timezone(), start, end, definitionVersion, currency);
            long watermark =
                    dailyMetricsRepository.findAggregatedWatermarkSum(job.tenantId(), job.timezone(), start, end);
            return new SalesSnapshot(rows, watermark);
        });

        BoundedCsvWriter writer = FormulaSafeCsvSerializer.newBoundedWriter(SALES_HEADERS, maxRows, maxBytes);
        for (DailyMetricRecord r : loaded.rows()) {
            writer.writeRow(buildSalesRow(r));
        }
        return new GeneratedExportReport(writer.finish(), loaded.watermarkSum(), snapshotAt);
    }

    private static List<CsvCell> buildSalesRow(DailyMetricRecord r) {
        return List.of(
                CsvCell.trustedCode(r.metricDay().toString()),
                CsvCell.trustedCode(r.timezone().zoneName()),
                CsvCell.trustedCode(r.currency()),
                CsvCell.signedInt(r.definitionVersion()),
                CsvCell.signedInt(r.eligibleOrderCount()),
                CsvCell.signedInt(r.prepaidOrderCount()),
                CsvCell.signedInt(r.codOrderCount()),
                CsvCell.signedInt(r.replacementOrderCount()),
                CsvCell.signedInt(r.cancelledOrderCount()),
                CsvCell.signedInt(r.refundCount()),
                CsvCell.signedInt(r.unitsSold()),
                CsvCell.signedLong(r.grossMerchandiseValuePaise()),
                CsvCell.exactInrFromPaise(r.grossMerchandiseValuePaise()),
                CsvCell.signedLong(r.grossSalesPaise()),
                CsvCell.exactInrFromPaise(r.grossSalesPaise()),
                CsvCell.signedLong(r.discountsPaise()),
                CsvCell.exactInrFromPaise(r.discountsPaise()),
                CsvCell.signedLong(r.merchandiseTaxablePaise()),
                CsvCell.exactInrFromPaise(r.merchandiseTaxablePaise()),
                CsvCell.signedLong(r.shippingPaise()),
                CsvCell.exactInrFromPaise(r.shippingPaise()),
                CsvCell.signedLong(r.codFeePaise()),
                CsvCell.exactInrFromPaise(r.codFeePaise()),
                CsvCell.signedLong(r.taxPaise()),
                CsvCell.exactInrFromPaise(r.taxPaise()),
                CsvCell.signedLong(r.capturedPaymentPaise()),
                CsvCell.exactInrFromPaise(r.capturedPaymentPaise()),
                CsvCell.signedLong(r.codCollectedPaise()),
                CsvCell.exactInrFromPaise(r.codCollectedPaise()),
                CsvCell.signedLong(r.successfulRefundPaise()),
                CsvCell.exactInrFromPaise(r.successfulRefundPaise()),
                CsvCell.signedLong(r.recognizedProductRefundPaise()),
                CsvCell.exactInrFromPaise(r.recognizedProductRefundPaise()),
                CsvCell.signedLong(r.cancelledUnrefundedProductPaise()),
                CsvCell.exactInrFromPaise(r.cancelledUnrefundedProductPaise()),
                CsvCell.signedLong(r.netSalesPaise()),
                CsvCell.exactInrFromPaise(r.netSalesPaise()),
                CsvCell.signedInt(r.sourceEventCount()));
    }

    private GeneratedExportReport generateInventoryReport(
            ExportJobRecord job, Instant snapshotAt, int maxRows, long maxBytes) {
        JsonNode filters = parseFilters(job.filtersJson());
        UUID locationId = filters.hasNonNull("locationId")
                ? UUID.fromString(filters.get("locationId").asString())
                : null;
        Boolean lowStockOnly =
                filters.hasNonNull("lowStockOnly") ? filters.get("lowStockOnly").asBoolean() : null;

        BoundedCsvWriter writer = FormulaSafeCsvSerializer.newBoundedWriter(INVENTORY_HEADERS, maxRows, maxBytes);
        Instant cursorCreatedAt = null;
        UUID cursorId = null;
        while (true) {
            List<InventoryExportRow> page = inventoryReadFacade.listInventoryForExport(
                    job.tenantId(), locationId, lowStockOnly, snapshotAt, cursorCreatedAt, cursorId, PAGE_BATCH_SIZE);
            if (page.isEmpty()) {
                break;
            }
            List<UUID> variantIds =
                    page.stream().map(InventoryExportRow::variantId).distinct().toList();
            Map<UUID, VariantSummary> summaries =
                    catalogReadFacade.findVariantSummariesByIds(job.tenantId(), variantIds);
            for (InventoryExportRow row : page) {
                writer.writeRow(buildInventoryRow(row, summaries.get(row.variantId()), job.timezone()));
            }
            if (page.size() < PAGE_BATCH_SIZE) {
                break;
            }
            InventoryExportRow last = page.getLast();
            cursorCreatedAt = last.createdAt();
            cursorId = last.inventoryId();
        }
        return new GeneratedExportReport(writer.finish(), null, snapshotAt);
    }

    private static List<CsvCell> buildInventoryRow(
            InventoryExportRow row, VariantSummary summary, AnalyticsTimezone timezone) {
        String productId = summary != null && summary.productId() != null
                ? summary.productId().toString()
                : "";
        String productTitle = summary != null ? summary.productTitle() : "";
        String productStatus = summary != null && summary.productStatus() != null
                ? summary.productStatus().name()
                : "";
        String sku = summary != null ? summary.sku() : "";
        boolean variantActive = summary != null && summary.variantActive();
        return List.of(
                CsvCell.trustedCode(row.inventoryId().toString()),
                CsvCell.untrustedText(row.locationCode()),
                CsvCell.untrustedText(row.locationName()),
                CsvCell.bool(row.locationActive()),
                CsvCell.trustedCode(productId),
                CsvCell.untrustedText(productTitle),
                CsvCell.trustedCode(productStatus),
                CsvCell.trustedCode(row.variantId().toString()),
                CsvCell.untrustedText(sku),
                CsvCell.bool(variantActive),
                CsvCell.signedInt(row.onHand()),
                CsvCell.signedInt(row.reserved()),
                CsvCell.signedInt(row.allocated()),
                CsvCell.signedInt(row.available()),
                CsvCell.signedInt(row.quarantine()),
                CsvCell.signedInt(row.threshold()),
                CsvCell.bool(row.lowStock()),
                CsvCell.trustedCode(formatTimestamp(row.updatedAt(), timezone)));
    }

    private GeneratedExportReport generateTaxReport(
            ExportJobRecord job, Instant snapshotAt, int maxRows, long maxBytes) {
        LocalDate start = Objects.requireNonNull(job.rangeStartDate(), "TAX export requires rangeStartDate");
        LocalDate end = Objects.requireNonNull(job.rangeEndDate(), "TAX export requires rangeEndDate");
        Instant startInclusiveUtc = job.timezone().dayStartUtc(start);
        Instant endExclusiveUtc = job.timezone().nextDayStartUtc(end);

        BoundedCsvWriter writer = FormulaSafeCsvSerializer.newBoundedWriter(TAX_HEADERS, maxRows, maxBytes);
        Instant cursorIssuedAt = null;
        UUID cursorId = null;
        while (true) {
            List<TaxDocumentSnapshot> page = orderAnalyticsReadService.listTaxDocumentsForExport(
                    job.tenantId(),
                    startInclusiveUtc,
                    endExclusiveUtc,
                    snapshotAt,
                    cursorIssuedAt,
                    cursorId,
                    PAGE_BATCH_SIZE);
            if (page.isEmpty()) {
                break;
            }
            for (TaxDocumentSnapshot doc : page) {
                writeTaxDocumentRows(writer, doc, job.timezone());
            }
            if (page.size() < PAGE_BATCH_SIZE) {
                break;
            }
            TaxDocumentSnapshot last = page.getLast();
            cursorIssuedAt = last.issuedAt();
            cursorId = last.invoiceId();
        }
        return new GeneratedExportReport(writer.finish(), null, snapshotAt);
    }

    private static void writeTaxDocumentRows(
            BoundedCsvWriter writer, TaxDocumentSnapshot doc, AnalyticsTimezone timezone) {
        long sign = doc.type() == InvoiceType.CREDIT_NOTE ? -1L : 1L;
        long itemsTaxable = 0L;
        long itemsCgst = 0L;
        long itemsSgst = 0L;
        long itemsUtgst = 0L;
        long itemsIgst = 0L;
        long itemsTax = 0L;
        long itemsTotal = 0L;

        for (TaxDocumentLineSnapshot line : doc.lines()) {
            writer.writeRow(buildTaxMerchandiseRow(doc, line, sign, timezone));
            itemsTaxable = Math.addExact(itemsTaxable, line.taxablePaise());
            itemsCgst = Math.addExact(itemsCgst, line.cgstPaise());
            itemsSgst = Math.addExact(itemsSgst, line.sgstPaise());
            itemsUtgst = Math.addExact(itemsUtgst, line.utgstPaise());
            itemsIgst = Math.addExact(itemsIgst, line.igstPaise());
            itemsTax = Math.addExact(itemsTax, line.taxPaise());
            itemsTotal = Math.addExact(itemsTotal, line.lineTotalPaise());
        }

        long residualTaxable = Math.subtractExact(doc.taxablePaise(), itemsTaxable);
        long residualCgst = Math.subtractExact(doc.cgstPaise(), itemsCgst);
        long residualSgst = Math.subtractExact(doc.sgstPaise(), itemsSgst);
        long residualUtgst = Math.subtractExact(doc.utgstPaise(), itemsUtgst);
        long residualIgst = Math.subtractExact(doc.igstPaise(), itemsIgst);
        long residualTax = Math.subtractExact(doc.taxPaise(), itemsTax);
        long residualTotal = Math.subtractExact(doc.grandTotalPaise(), itemsTotal);

        if (residualTaxable != 0L || residualTax != 0L || residualTotal != 0L) {
            writer.writeRow(buildTaxAncillaryRow(
                    doc,
                    sign,
                    timezone,
                    residualTaxable,
                    residualCgst,
                    residualSgst,
                    residualUtgst,
                    residualIgst,
                    residualTax,
                    residualTotal));
        }
    }

    private static List<CsvCell> buildTaxMerchandiseRow(
            TaxDocumentSnapshot doc, TaxDocumentLineSnapshot line, long sign, AnalyticsTimezone timezone) {
        return buildTaxRow(
                doc,
                timezone,
                "MERCHANDISE",
                line.skuSnapshot(),
                line.titleSnapshot(),
                line.hsnCode(),
                line.taxClass(),
                line.gstRateBps(),
                Math.multiplyExact(sign, line.quantity()),
                Math.multiplyExact(sign, line.taxablePaise()),
                Math.multiplyExact(sign, line.cgstPaise()),
                Math.multiplyExact(sign, line.sgstPaise()),
                Math.multiplyExact(sign, line.utgstPaise()),
                Math.multiplyExact(sign, line.igstPaise()),
                Math.multiplyExact(sign, line.taxPaise()),
                Math.multiplyExact(sign, line.lineTotalPaise()));
    }

    private static List<CsvCell> buildTaxAncillaryRow(
            TaxDocumentSnapshot doc,
            long sign,
            AnalyticsTimezone timezone,
            long residualTaxable,
            long residualCgst,
            long residualSgst,
            long residualUtgst,
            long residualIgst,
            long residualTax,
            long residualTotal) {
        return buildTaxRow(
                doc,
                timezone,
                "ANCILLARY_CHARGES",
                "SHIPPING_COD",
                "Ancillary Shipping and COD Charges",
                "",
                "ANCILLARY",
                0,
                0L,
                Math.multiplyExact(sign, residualTaxable),
                Math.multiplyExact(sign, residualCgst),
                Math.multiplyExact(sign, residualSgst),
                Math.multiplyExact(sign, residualUtgst),
                Math.multiplyExact(sign, residualIgst),
                Math.multiplyExact(sign, residualTax),
                Math.multiplyExact(sign, residualTotal));
    }

    private static List<CsvCell> buildTaxRow(
            TaxDocumentSnapshot doc,
            AnalyticsTimezone timezone,
            String lineKind,
            String sku,
            String title,
            String hsnCode,
            String taxClass,
            int gstRateBps,
            long signedQty,
            long signedTaxable,
            long signedCgst,
            long signedSgst,
            long signedUtgst,
            long signedIgst,
            long signedTax,
            long signedTotal) {
        LocalDate reportingDate = timezone.dayOf(doc.issuedAt());
        return List.of(
                CsvCell.trustedCode(reportingDate.toString()),
                CsvCell.trustedCode(formatTimestamp(doc.issuedAt(), timezone)),
                CsvCell.trustedCode(timezone.zoneName()),
                CsvCell.trustedCode(doc.type().name()),
                CsvCell.trustedCode(doc.documentKind().name()),
                CsvCell.untrustedText(doc.fiscalSeries()),
                CsvCell.untrustedText(doc.invoiceNumber()),
                CsvCell.untrustedText(doc.originalInvoiceNumber()),
                CsvCell.untrustedText(doc.orderDisplayNumber()),
                CsvCell.untrustedText(doc.sellerLegalName()),
                CsvCell.untrustedText(doc.sellerGstin()),
                CsvCell.untrustedText(doc.sellerStateCode()),
                CsvCell.untrustedText(doc.placeOfSupplyStateCode()),
                CsvCell.untrustedText(doc.supplyType()),
                CsvCell.trustedCode(lineKind),
                CsvCell.untrustedText(sku),
                CsvCell.untrustedText(title),
                CsvCell.untrustedText(hsnCode),
                CsvCell.untrustedText(taxClass),
                CsvCell.signedInt(gstRateBps),
                CsvCell.trustedCode(doc.currency()),
                CsvCell.signedLong(signedQty),
                CsvCell.signedLong(signedTaxable),
                CsvCell.exactInrFromPaise(signedTaxable),
                CsvCell.signedLong(signedCgst),
                CsvCell.exactInrFromPaise(signedCgst),
                CsvCell.signedLong(signedSgst),
                CsvCell.exactInrFromPaise(signedSgst),
                CsvCell.signedLong(signedUtgst),
                CsvCell.exactInrFromPaise(signedUtgst),
                CsvCell.signedLong(signedIgst),
                CsvCell.exactInrFromPaise(signedIgst),
                CsvCell.signedLong(signedTax),
                CsvCell.exactInrFromPaise(signedTax),
                CsvCell.signedLong(signedTotal),
                CsvCell.exactInrFromPaise(signedTotal));
    }

    private static String formatTimestamp(Instant instant, AnalyticsTimezone timezone) {
        if (instant == null) {
            return "";
        }
        return ISO_INSTANT_FMT.format(ZonedDateTime.ofInstant(instant, timezone.zoneId()));
    }

    private JsonNode parseFilters(String filtersJson) {
        if (filtersJson == null || filtersJson.isBlank()) {
            return jsonMapper.createObjectNode();
        }
        try {
            return jsonMapper.readTree(filtersJson);
        } catch (RuntimeException ex) {
            return jsonMapper.createObjectNode();
        }
    }
}
