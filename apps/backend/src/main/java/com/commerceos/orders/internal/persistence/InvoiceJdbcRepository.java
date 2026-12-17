package com.commerceos.orders.internal.persistence;

import com.commerceos.orders.domain.Invoice;
import com.commerceos.orders.domain.InvoiceDocumentKind;
import com.commerceos.orders.domain.InvoiceItem;
import com.commerceos.orders.domain.InvoicePdfStatus;
import com.commerceos.orders.domain.InvoiceType;
import com.commerceos.orders.domain.RefundCreditNoteLink;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for tenant-scoped immutable financial invoices and line breakdowns under
 * PostgreSQL {@code FORCE ROW LEVEL SECURITY}.
 */
@Repository
public class InvoiceJdbcRepository {

    private static final String INVOICE_COLUMNS = """
            id, tenant_id, order_id, shipment_id, type, document_kind, original_invoice_id,
            fiscal_series, invoice_number, currency, subtotal_paise, discount_paise,
            shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise,
            cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
            snapshot::text AS snapshot_json, issued_by, issued_at, pdf_status, object_key,
            pdf_sha256, pdf_size_bytes, pdf_generated_at, pdf_last_error, version,
            created_at, updated_at
            """;

    private static final String INVOICE_ITEM_COLUMNS = """
            id, tenant_id, invoice_id, order_id, order_item_id, quantity,
            sku_snapshot, title_snapshot, hsn_code, tax_class, gst_rate_bps,
            subtotal_paise, discount_paise, taxable_paise, cgst_paise, sgst_paise,
            utgst_paise, igst_paise, tax_paise, line_total_paise, created_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public InvoiceJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insertInvoice(Invoice invoice) {
        tenantTxExecutor.bindCurrentTransactionToTenant(invoice.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.invoices (
                            id, tenant_id, order_id, shipment_id, type, document_kind, original_invoice_id,
                            fiscal_series, invoice_number, currency, subtotal_paise, discount_paise,
                            shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise,
                            cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
                            snapshot, issued_by, issued_at, pdf_status, object_key, pdf_sha256,
                            pdf_size_bytes, pdf_generated_at, pdf_last_error, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :shipmentId, :type, :documentKind, :originalInvoiceId,
                            :fiscalSeries, :invoiceNumber, :currency, :subtotal, :discount,
                            :shipping, :shippingDiscount, :codFee, :taxable,
                            :cgst, :sgst, :utgst, :igst, :taxTotal, :grandTotal,
                            cast(:snapshotJson as jsonb), :issuedBy, :issuedAt, :pdfStatus, :objectKey,
                            :pdfSha256, :pdfSizeBytes, :pdfGeneratedAt, :pdfLastError, :version,
                            :createdAt, :updatedAt
                        )
                        """)
                .param("id", invoice.id())
                .param("tenantId", invoice.tenantId())
                .param("orderId", invoice.orderId())
                .param("shipmentId", invoice.shipmentId())
                .param("type", invoice.type().name())
                .param("documentKind", invoice.documentKind().name())
                .param("originalInvoiceId", invoice.originalInvoiceId())
                .param("fiscalSeries", invoice.fiscalSeries())
                .param("invoiceNumber", invoice.invoiceNumber())
                .param("currency", invoice.currency())
                .param("subtotal", invoice.subtotalPaise())
                .param("discount", invoice.discountPaise())
                .param("shipping", invoice.shippingPaise())
                .param("shippingDiscount", invoice.shippingDiscountPaise())
                .param("codFee", invoice.codFeePaise())
                .param("taxable", invoice.taxablePaise())
                .param("cgst", invoice.cgstPaise())
                .param("sgst", invoice.sgstPaise())
                .param("utgst", invoice.utgstPaise())
                .param("igst", invoice.igstPaise())
                .param("taxTotal", invoice.taxPaise())
                .param("grandTotal", invoice.grandTotalPaise())
                .param("snapshotJson", invoice.snapshotJson())
                .param("issuedBy", invoice.issuedBy())
                .param("issuedAt", utc(invoice.issuedAt()))
                .param("pdfStatus", invoice.pdfStatus().name())
                .param("objectKey", invoice.objectKey())
                .param("pdfSha256", invoice.pdfSha256())
                .param("pdfSizeBytes", invoice.pdfSizeBytes())
                .param("pdfGeneratedAt", utc(invoice.pdfGeneratedAt()))
                .param("pdfLastError", invoice.pdfLastError())
                .param("version", invoice.version())
                .param("createdAt", utc(invoice.createdAt()))
                .param("updatedAt", utc(invoice.updatedAt()))
                .update();
    }

    public void insertInvoiceItems(List<InvoiceItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        tenantTxExecutor.bindCurrentTransactionToTenant(items.getFirst().tenantId());
        for (InvoiceItem item : items) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.invoice_items (
                                id, tenant_id, invoice_id, order_id, order_item_id, quantity,
                                sku_snapshot, title_snapshot, hsn_code, tax_class, gst_rate_bps,
                                subtotal_paise, discount_paise, taxable_paise, cgst_paise, sgst_paise,
                                utgst_paise, igst_paise, tax_paise, line_total_paise, created_at
                            ) VALUES (
                                :id, :tenantId, :invoiceId, :orderId, :orderItemId, :quantity,
                                :sku, :title, :hsnCode, :taxClass, :gstRateBps,
                                :subtotal, :discount, :taxable, :cgst, :sgst,
                                :utgst, :igst, :taxTotal, :lineTotal, :createdAt
                            )
                            """)
                    .param("id", item.id())
                    .param("tenantId", item.tenantId())
                    .param("invoiceId", item.invoiceId())
                    .param("orderId", item.orderId())
                    .param("orderItemId", item.orderItemId())
                    .param("quantity", item.quantity())
                    .param("sku", item.skuSnapshot())
                    .param("title", item.titleSnapshot())
                    .param("hsnCode", item.hsnCode())
                    .param("taxClass", item.taxClass())
                    .param("gstRateBps", item.gstRateBps())
                    .param("subtotal", item.subtotalPaise())
                    .param("discount", item.discountPaise())
                    .param("taxable", item.taxablePaise())
                    .param("cgst", item.cgstPaise())
                    .param("sgst", item.sgstPaise())
                    .param("utgst", item.utgstPaise())
                    .param("igst", item.igstPaise())
                    .param("taxTotal", item.taxPaise())
                    .param("lineTotal", item.lineTotalPaise())
                    .param("createdAt", utc(item.createdAt()))
                    .update();
        }
    }

    public Optional<Invoice> findById(UUID tenantId, UUID invoiceId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + INVOICE_COLUMNS + " FROM public.invoices WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", invoiceId)
                .query(this::mapInvoice)
                .optional();
    }

    public Optional<Invoice> findByShipmentId(UUID tenantId, UUID shipmentId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + INVOICE_COLUMNS
                        + " FROM public.invoices WHERE tenant_id = :tenantId AND shipment_id = :shipmentId"
                        + " AND type = 'INVOICE'")
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .query(this::mapInvoice)
                .optional();
    }

    public List<Invoice> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + INVOICE_COLUMNS
                        + " FROM public.invoices WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " AND type = 'INVOICE'"
                        + " ORDER BY issued_at ASC, invoice_number ASC, id ASC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapInvoice)
                .list();
    }

    public List<Invoice> lockOriginalInvoicesByOrderIdForUpdate(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + INVOICE_COLUMNS
                        + " FROM public.invoices WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " AND type = 'INVOICE'"
                        + " ORDER BY issued_at ASC, invoice_number ASC, id ASC FOR UPDATE")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapInvoice)
                .list();
    }

    public List<Invoice> findCreditNotesByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + INVOICE_COLUMNS
                        + " FROM public.invoices WHERE tenant_id = :tenantId AND order_id = :orderId"
                        + " AND type = 'CREDIT_NOTE'"
                        + " ORDER BY issued_at ASC, invoice_number ASC, id ASC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapInvoice)
                .list();
    }

    public List<Invoice> findCreditNotesByOriginalInvoiceId(UUID tenantId, UUID originalInvoiceId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + INVOICE_COLUMNS
                        + " FROM public.invoices WHERE tenant_id = :tenantId"
                        + " AND original_invoice_id = :originalInvoiceId AND type = 'CREDIT_NOTE'"
                        + " ORDER BY issued_at ASC, invoice_number ASC, id ASC")
                .param("tenantId", tenantId)
                .param("originalInvoiceId", originalInvoiceId)
                .query(this::mapInvoice)
                .list();
    }

    public List<InvoiceItem> findItemsByInvoiceId(UUID tenantId, UUID invoiceId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + INVOICE_ITEM_COLUMNS
                        + " FROM public.invoice_items WHERE tenant_id = :tenantId AND invoice_id = :invoiceId"
                        + " ORDER BY order_item_id ASC, id ASC")
                .param("tenantId", tenantId)
                .param("invoiceId", invoiceId)
                .query(this::mapInvoiceItem)
                .list();
    }

    public List<InvoiceItem> findItemsByInvoiceIds(UUID tenantId, List<UUID> invoiceIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (invoiceIds == null || invoiceIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("SELECT " + INVOICE_ITEM_COLUMNS
                        + " FROM public.invoice_items WHERE tenant_id = :tenantId AND invoice_id IN (:invoiceIds)"
                        + " ORDER BY invoice_id ASC, order_item_id ASC, id ASC")
                .param("tenantId", tenantId)
                .param("invoiceIds", invoiceIds)
                .query(this::mapInvoiceItem)
                .list();
    }

    public record TaxExportInvoiceRow(Invoice invoice, String orderDisplayNumber, String originalInvoiceNumber) {}

    public List<TaxExportInvoiceRow> listForTaxExport(
            UUID tenantId,
            Instant startInclusiveUtc,
            Instant endExclusiveUtc,
            Instant snapshotAt,
            Instant cursorIssuedAt,
            UUID cursorId,
            int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT inv.id, inv.tenant_id, inv.order_id, inv.shipment_id, inv.type, inv.document_kind,
                       inv.original_invoice_id, inv.fiscal_series, inv.invoice_number, inv.currency,
                       inv.subtotal_paise, inv.discount_paise, inv.shipping_paise, inv.shipping_discount_paise,
                       inv.cod_fee_paise, inv.taxable_paise, inv.cgst_paise, inv.sgst_paise, inv.utgst_paise,
                       inv.igst_paise, inv.tax_paise, inv.grand_total_paise,
                       inv.snapshot::text AS snapshot_json, inv.issued_by, inv.issued_at, inv.pdf_status,
                       inv.object_key, inv.pdf_sha256, inv.pdf_size_bytes, inv.pdf_generated_at,
                       inv.pdf_last_error, inv.version, inv.created_at, inv.updated_at,
                       o.display_number AS order_display_number,
                       orig.invoice_number AS original_invoice_number
                FROM public.invoices inv
                JOIN public.orders o ON o.tenant_id = inv.tenant_id AND o.id = inv.order_id
                LEFT JOIN public.invoices orig
                  ON orig.tenant_id = inv.tenant_id AND orig.id = inv.original_invoice_id
                WHERE inv.tenant_id = :tenantId
                  AND o.is_test = false
                  AND inv.issued_at >= :startInclusive
                  AND inv.issued_at < :endExclusive
                  AND inv.issued_at <= :snapshotAt
                """);
        if (cursorIssuedAt != null && cursorId != null) {
            sql.append(
                    " AND (inv.issued_at > :cursorIssuedAt OR (inv.issued_at = :cursorIssuedAt AND inv.id > :cursorId))");
        }
        sql.append(" ORDER BY inv.issued_at ASC, inv.id ASC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient
                .sql(sql.toString())
                .param("tenantId", tenantId)
                .param("startInclusive", utc(startInclusiveUtc))
                .param("endExclusive", utc(endExclusiveUtc))
                .param("snapshotAt", utc(snapshotAt));
        if (cursorIssuedAt != null && cursorId != null) {
            spec = spec.param("cursorIssuedAt", utc(cursorIssuedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limit)
                .query((rs, rowNum) -> new TaxExportInvoiceRow(
                        mapInvoice(rs, rowNum),
                        rs.getString("order_display_number"),
                        rs.getString("original_invoice_number")))
                .list();
    }

    public List<InvoiceItem> findItemsByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT ii.id, ii.tenant_id, ii.invoice_id, ii.order_id, ii.order_item_id, ii.quantity,
                               ii.sku_snapshot, ii.title_snapshot, ii.hsn_code, ii.tax_class, ii.gst_rate_bps,
                               ii.subtotal_paise, ii.discount_paise, ii.taxable_paise, ii.cgst_paise, ii.sgst_paise,
                               ii.utgst_paise, ii.igst_paise, ii.tax_paise, ii.line_total_paise, ii.created_at
                        FROM public.invoice_items ii
                        JOIN public.invoices inv ON inv.tenant_id = ii.tenant_id AND inv.id = ii.invoice_id
                        WHERE ii.tenant_id = :tenantId
                          AND ii.order_id = :orderId
                          AND inv.type = 'INVOICE'
                        ORDER BY ii.created_at ASC, ii.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapInvoiceItem)
                .list();
    }

    public List<InvoiceItem> findCreditNoteItemsByOriginalInvoiceId(UUID tenantId, UUID originalInvoiceId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT ii.id, ii.tenant_id, ii.invoice_id, ii.order_id, ii.order_item_id, ii.quantity,
                               ii.sku_snapshot, ii.title_snapshot, ii.hsn_code, ii.tax_class, ii.gst_rate_bps,
                               ii.subtotal_paise, ii.discount_paise, ii.taxable_paise, ii.cgst_paise, ii.sgst_paise,
                               ii.utgst_paise, ii.igst_paise, ii.tax_paise, ii.line_total_paise, ii.created_at
                        FROM public.invoice_items ii
                        JOIN public.invoices inv ON inv.tenant_id = ii.tenant_id AND inv.id = ii.invoice_id
                        WHERE ii.tenant_id = :tenantId
                          AND inv.original_invoice_id = :originalInvoiceId
                          AND inv.type = 'CREDIT_NOTE'
                        ORDER BY ii.created_at ASC, ii.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("originalInvoiceId", originalInvoiceId)
                .query(this::mapInvoiceItem)
                .list();
    }

    public void insertCreditNoteLink(RefundCreditNoteLink link) {
        tenantTxExecutor.bindCurrentTransactionToTenant(link.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.refund_credit_note_links (
                            id, tenant_id, refund_id, order_id, original_invoice_id, credit_note_id,
                            operation_key, allocated_subtotal_paise, allocated_discount_paise,
                            allocated_shipping_paise, allocated_shipping_discount_paise,
                            allocated_cod_fee_paise, allocated_taxable_paise, allocated_tax_paise,
                            allocated_total_paise, created_at
                        ) VALUES (
                            :id, :tenantId, :refundId, :orderId, :originalInvoiceId, :creditNoteId,
                            :operationKey, :subtotal, :discount,
                            :shipping, :shippingDiscount,
                            :codFee, :taxable, :tax,
                            :total, :createdAt
                        )
                        """)
                .param("id", link.id())
                .param("tenantId", link.tenantId())
                .param("refundId", link.refundId())
                .param("orderId", link.orderId())
                .param("originalInvoiceId", link.originalInvoiceId())
                .param("creditNoteId", link.creditNoteId())
                .param("operationKey", link.operationKey())
                .param("subtotal", link.allocatedSubtotalPaise())
                .param("discount", link.allocatedDiscountPaise())
                .param("shipping", link.allocatedShippingPaise())
                .param("shippingDiscount", link.allocatedShippingDiscountPaise())
                .param("codFee", link.allocatedCodFeePaise())
                .param("taxable", link.allocatedTaxablePaise())
                .param("tax", link.allocatedTaxPaise())
                .param("total", link.allocatedTotalPaise())
                .param("createdAt", utc(link.createdAt()))
                .update();
    }

    public List<RefundCreditNoteLink> findCreditNoteLinksByRefundId(UUID tenantId, UUID refundId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, refund_id, order_id, original_invoice_id, credit_note_id,
                               operation_key, allocated_subtotal_paise, allocated_discount_paise,
                               allocated_shipping_paise, allocated_shipping_discount_paise,
                               allocated_cod_fee_paise, allocated_taxable_paise, allocated_tax_paise,
                               allocated_total_paise, created_at
                        FROM public.refund_credit_note_links
                        WHERE tenant_id = :tenantId AND refund_id = :refundId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("refundId", refundId)
                .query(this::mapCreditNoteLink)
                .list();
    }

    public List<RefundCreditNoteLink> findCreditNoteLinksByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, refund_id, order_id, original_invoice_id, credit_note_id,
                               operation_key, allocated_subtotal_paise, allocated_discount_paise,
                               allocated_shipping_paise, allocated_shipping_discount_paise,
                               allocated_cod_fee_paise, allocated_taxable_paise, allocated_tax_paise,
                               allocated_total_paise, created_at
                        FROM public.refund_credit_note_links
                        WHERE tenant_id = :tenantId AND order_id = :orderId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::mapCreditNoteLink)
                .list();
    }

    public int markPdfReady(
            UUID tenantId,
            UUID invoiceId,
            long expectedVersion,
            String objectKey,
            String pdfSha256,
            long sizeBytes,
            Instant generatedAt,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.invoices
                        SET pdf_status = 'READY',
                            object_key = :objectKey,
                            pdf_sha256 = :pdfSha256,
                            pdf_size_bytes = :sizeBytes,
                            pdf_generated_at = COALESCE(pdf_generated_at, :generatedAt),
                            pdf_last_error = NULL,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :invoiceId
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("invoiceId", invoiceId)
                .param("expectedVersion", expectedVersion)
                .param("objectKey", objectKey)
                .param("pdfSha256", pdfSha256)
                .param("sizeBytes", sizeBytes)
                .param("generatedAt", utc(generatedAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int markPdfFailed(UUID tenantId, UUID invoiceId, long expectedVersion, String safeError, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.invoices
                        SET pdf_status = 'FAILED',
                            pdf_last_error = :safeError,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :invoiceId
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("invoiceId", invoiceId)
                .param("expectedVersion", expectedVersion)
                .param("safeError", safeError)
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    private Invoice mapInvoice(ResultSet rs, int rowNum) throws SQLException {
        return new Invoice(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("shipment_id", UUID.class),
                InvoiceType.valueOf(rs.getString("type")),
                InvoiceDocumentKind.valueOf(rs.getString("document_kind")),
                rs.getObject("original_invoice_id", UUID.class),
                rs.getString("fiscal_series"),
                rs.getString("invoice_number"),
                rs.getString("currency"),
                rs.getLong("subtotal_paise"),
                rs.getLong("discount_paise"),
                rs.getLong("shipping_paise"),
                rs.getLong("shipping_discount_paise"),
                rs.getLong("cod_fee_paise"),
                rs.getLong("taxable_paise"),
                rs.getLong("cgst_paise"),
                rs.getLong("sgst_paise"),
                rs.getLong("utgst_paise"),
                rs.getLong("igst_paise"),
                rs.getLong("tax_paise"),
                rs.getLong("grand_total_paise"),
                rs.getString("snapshot_json"),
                rs.getString("issued_by"),
                toInstant(rs.getObject("issued_at", OffsetDateTime.class)),
                InvoicePdfStatus.valueOf(rs.getString("pdf_status")),
                rs.getString("object_key"),
                rs.getString("pdf_sha256"),
                rs.getObject("pdf_size_bytes", Long.class),
                toInstant(rs.getObject("pdf_generated_at", OffsetDateTime.class)),
                rs.getString("pdf_last_error"),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private InvoiceItem mapInvoiceItem(ResultSet rs, int rowNum) throws SQLException {
        return new InvoiceItem(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("invoice_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("order_item_id", UUID.class),
                rs.getInt("quantity"),
                rs.getString("sku_snapshot"),
                rs.getString("title_snapshot"),
                rs.getString("hsn_code"),
                rs.getString("tax_class"),
                rs.getInt("gst_rate_bps"),
                rs.getLong("subtotal_paise"),
                rs.getLong("discount_paise"),
                rs.getLong("taxable_paise"),
                rs.getLong("cgst_paise"),
                rs.getLong("sgst_paise"),
                rs.getLong("utgst_paise"),
                rs.getLong("igst_paise"),
                rs.getLong("tax_paise"),
                rs.getLong("line_total_paise"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    }

    private RefundCreditNoteLink mapCreditNoteLink(ResultSet rs, int rowNum) throws SQLException {
        return new RefundCreditNoteLink(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("refund_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("original_invoice_id", UUID.class),
                rs.getObject("credit_note_id", UUID.class),
                rs.getString("operation_key"),
                rs.getLong("allocated_subtotal_paise"),
                rs.getLong("allocated_discount_paise"),
                rs.getLong("allocated_shipping_paise"),
                rs.getLong("allocated_shipping_discount_paise"),
                rs.getLong("allocated_cod_fee_paise"),
                rs.getLong("allocated_taxable_paise"),
                rs.getLong("allocated_tax_paise"),
                rs.getLong("allocated_total_paise"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
