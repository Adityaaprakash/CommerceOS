package com.commerceos.orders.application;

import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.CustomerCheckoutSummary;
import com.commerceos.orders.application.OrderInvoiceDtos.InvoicePartySnapshot;
import com.commerceos.orders.application.OrderInvoiceDtos.InvoiceSellerSnapshot;
import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceItemResponse;
import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceListResponse;
import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceResponse;
import com.commerceos.orders.domain.Invoice;
import com.commerceos.orders.domain.InvoiceItem;
import com.commerceos.orders.domain.InvoicePdfStatus;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.internal.persistence.InvoiceJdbcRepository;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.PresignedUrl;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * RBAC/ownership-enforced invoice retrieval, recoverable off-transaction PDF generation, private S3
 * storage persistence, and short-lived signed download URL issuance.
 */
@Service
public class OrderInvoiceService {

    private static final Logger LOG = LoggerFactory.getLogger(OrderInvoiceService.class);
    private static final Duration DOWNLOAD_URL_TTL = Duration.ofMinutes(5);
    private static final HexFormat HEX = HexFormat.of();

    private final MerchantAuthorizationGuard authGuard;
    private final CustomerReadFacade customerReadFacade;
    private final OrderJdbcRepository orderRepository;
    private final InvoiceJdbcRepository invoiceRepository;
    private final InvoicePdfRenderer pdfRenderer;
    private final StoragePort storagePort;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public OrderInvoiceService(
            MerchantAuthorizationGuard authGuard,
            CustomerReadFacade customerReadFacade,
            OrderJdbcRepository orderRepository,
            InvoiceJdbcRepository invoiceRepository,
            InvoicePdfRenderer pdfRenderer,
            StoragePort storagePort,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            JsonMapper jsonMapper,
            Clock clock) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.invoiceRepository = Objects.requireNonNull(invoiceRepository, "invoiceRepository must not be null");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Best-effort post-commit hook invoked right after dispatch TX commits. Failures mark operational
     * PDF status cleanly without ever rolling back dispatch or consuming duplicate invoice numbers.
     */
    public void tryGenerateAndStorePdfBestEffort(UUID tenantId, UUID invoiceId) {
        try {
            ensurePdfReady(tenantId, invoiceId);
        } catch (RuntimeException ex) {
            LOG.warn("Invoice PDF generation deferred for invoiceId={}", invoiceId);
        }
    }

    public OrderInvoiceResponse getMerchantOrderInvoice(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, UUID shipmentId) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        return getAuthorizedOrderInvoice(
                tenantId,
                orderId,
                shipmentId,
                null,
                ActorType.MERCHANT_USER,
                workspace.merchantUserId().toString());
    }

    public OrderInvoiceListResponse listMerchantOrderInvoices(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        return listAuthorizedOrderInvoices(
                tenantId,
                orderId,
                ActorType.MERCHANT_USER,
                workspace.merchantUserId().toString());
    }

    public OrderInvoiceResponse getMerchantInvoiceById(AuthenticatedActor actor, UUID tenantId, UUID invoiceId) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        UUID orderId = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> invoiceRepository
                        .findById(tenantId, invoiceId)
                        .map(Invoice::orderId)
                        .orElseThrow(() -> CommerceOsException.notFound("Invoice was not found.")));
        return getAuthorizedOrderInvoice(
                tenantId,
                orderId,
                null,
                invoiceId,
                ActorType.MERCHANT_USER,
                workspace.merchantUserId().toString());
    }

    public OrderInvoiceResponse getShopperOrderInvoice(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, UUID shipmentId) {
        UUID customerId = requireOwnedShopperCustomerId(actor, tenantId, orderId);
        return getAuthorizedOrderInvoice(tenantId, orderId, shipmentId, null, ActorType.SHOPPER, customerId.toString());
    }

    public OrderInvoiceListResponse listShopperOrderInvoices(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        UUID customerId = requireOwnedShopperCustomerId(actor, tenantId, orderId);
        return listAuthorizedOrderInvoices(tenantId, orderId, ActorType.SHOPPER, customerId.toString());
    }

    public UUID requireOwnedShopperCustomerId(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        if (actor == null
                || actor.audience() != AuthAudience.SHOPPER
                || actor.authState() != AuthSessionState.AUTHENTICATED
                || actor.userId() == null
                || !tenantId.equals(actor.tenantId())) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Valid shopper session is required.");
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            CustomerCheckoutSummary customer = customerReadFacade
                    .findActiveCustomerForShopper(tenantId, actor.userId())
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            Order order = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            if (order.historicalCustomerExcluded()
                    || order.customerId() == null
                    || !order.customerId().equals(customer.customerId())) {
                throw CommerceOsException.notFound("Order was not found.");
            }
            return customer.customerId();
        });
    }

    private OrderInvoiceListResponse listAuthorizedOrderInvoices(
            UUID tenantId, UUID orderId, ActorType actorType, String actorId) {
        record LoadedOrderInvoices(Order order, List<UUID> invoiceIds) {}
        LoadedOrderInvoices loaded = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Order order = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            List<UUID> ids = invoiceRepository.findByOrderId(tenantId, orderId).stream()
                    .map(Invoice::id)
                    .toList();
            return new LoadedOrderInvoices(order, ids);
        });
        List<OrderInvoiceResponse> responses = loaded.invoiceIds().stream()
                .map(id -> {
                    Invoice ensured = ensurePdfReady(tenantId, id);
                    return buildSignedResponse(tenantId, ensured, actorType, actorId, false);
                })
                .toList();
        return new OrderInvoiceListResponse(
                loaded.order().id(), loaded.order().displayNumber().value(), responses);
    }

    private OrderInvoiceResponse getAuthorizedOrderInvoice(
            UUID tenantId, UUID orderId, UUID shipmentId, UUID invoiceId, ActorType actorType, String actorId) {
        UUID resolvedInvoiceId = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            if (invoiceId != null) {
                return invoiceRepository
                        .findById(tenantId, invoiceId)
                        .filter(inv -> inv.orderId().equals(orderId))
                        .map(Invoice::id)
                        .orElseThrow(() -> CommerceOsException.notFound("Invoice was not found."));
            }
            if (shipmentId != null) {
                return invoiceRepository
                        .findByShipmentId(tenantId, shipmentId)
                        .filter(inv -> inv.orderId().equals(orderId))
                        .map(Invoice::id)
                        .orElseThrow(() -> CommerceOsException.notFound("Invoice for shipment was not found."));
            }
            List<Invoice> all = invoiceRepository.findByOrderId(tenantId, orderId);
            if (all.isEmpty()) {
                throw CommerceOsException.notFound("No invoice has been issued for this order yet.");
            }
            return all.getLast().id();
        });

        Invoice ready = ensurePdfReady(tenantId, resolvedInvoiceId);
        return buildSignedResponse(tenantId, ready, actorType, actorId, true);
    }

    /**
     * Generates and stores private invoice PDF strictly outside database write locks, preserving
     * invoice numbers and financials even if rendering or storage temporarily fails.
     */
    public Invoice ensurePdfReady(UUID tenantId, UUID invoiceId) {
        record Loaded(Invoice invoice, List<InvoiceItem> items) {}
        Loaded loaded = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Invoice inv = invoiceRepository
                    .findById(tenantId, invoiceId)
                    .orElseThrow(() -> CommerceOsException.notFound("Invoice was not found."));
            List<InvoiceItem> items = invoiceRepository.findItemsByInvoiceId(tenantId, invoiceId);
            return new Loaded(inv, items);
        });

        Invoice current = loaded.invoice();
        if (current.pdfStatus() == InvoicePdfStatus.READY && current.objectKey() != null) {
            StoredObjectRef existingRef = new StoredObjectRef(StorageBucketPurpose.INVOICES, current.objectKey());
            if (storagePort.headObject(existingRef).isPresent()) {
                return current;
            }
        }

        String objectKey = deriveObjectKey(tenantId, current.fiscalSeries(), current.id());
        byte[] pdfBytes;
        try {
            pdfBytes = pdfRenderer.render(current, loaded.items());
            storagePort.putTrustedBytes(
                    new StoredObjectRef(StorageBucketPurpose.INVOICES, objectKey), "application/pdf", pdfBytes);
        } catch (RuntimeException ex) {
            recordPdfFailure(tenantId, invoiceId, current.version(), safeErrorSummary(ex));
            throw CommerceOsException.of(
                    ApiErrorCode.MEDIA_STORAGE_UNAVAILABLE,
                    "Invoice PDF generation or storage is temporarily unavailable; please retry.");
        }

        String sha256 = sha256Hex(pdfBytes);
        Instant now = clock.instant();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            invoiceRepository.markPdfReady(
                    tenantId, invoiceId, current.version(), objectKey, sha256, pdfBytes.length, now, now);
            return invoiceRepository
                    .findById(tenantId, invoiceId)
                    .orElseThrow(() -> new IllegalStateException("Invoice missing after PDF metadata update"));
        });
    }

    private void recordPdfFailure(UUID tenantId, UUID invoiceId, long expectedVersion, String safeError) {
        try {
            Instant now = clock.instant();
            tenantTxExecutor.executeInTenantTransaction(
                    tenantId,
                    () -> invoiceRepository.markPdfFailed(tenantId, invoiceId, expectedVersion, safeError, now));
        } catch (RuntimeException ignored) {
            // Preserve original availability error.
        }
    }

    public OrderInvoiceResponse toSignedDocumentResponse(
            UUID tenantId, Invoice document, ActorType actorType, String actorId, boolean recordAccessAudit) {
        return buildSignedResponse(tenantId, document, actorType, actorId, recordAccessAudit);
    }

    private OrderInvoiceResponse buildSignedResponse(
            UUID tenantId, Invoice invoice, ActorType actorType, String actorId, boolean recordAccessAudit) {
        PresignedUrl signed = storagePort.createPresignedDownload(
                new StoredObjectRef(StorageBucketPurpose.INVOICES, invoice.objectKey()), DOWNLOAD_URL_TTL);
        List<InvoiceItem> items = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> invoiceRepository.findItemsByInvoiceId(tenantId, invoice.id()));

        if (recordAccessAudit) {
            Instant now = clock.instant();
            tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                auditRecorder.recordTenant(new TenantAuditEntry(
                        tenantId,
                        actorId,
                        actorType,
                        null,
                        "orders.invoice_accessed",
                        "invoice:" + invoice.id(),
                        AuditResult.SUCCESS,
                        Map.of(
                                "orderId", invoice.orderId().toString(),
                                "invoiceNumber", invoice.invoiceNumber()),
                        now,
                        MDC.get("correlationId")));
                return null;
            });
        }

        JsonNode snap = parseSnapshot(invoice.snapshotJson());
        InvoiceSellerSnapshot seller = jsonMapper.convertValue(snap.path("seller"), InvoiceSellerSnapshot.class);
        InvoicePartySnapshot billing = jsonMapper.convertValue(snap.path("billingAddress"), InvoicePartySnapshot.class);
        InvoicePartySnapshot shipping =
                jsonMapper.convertValue(snap.path("shippingAddress"), InvoicePartySnapshot.class);
        List<OrderInvoiceItemResponse> itemResponses = items.stream()
                .map(i -> new OrderInvoiceItemResponse(
                        i.id(),
                        i.orderItemId(),
                        i.quantity(),
                        i.skuSnapshot(),
                        i.titleSnapshot(),
                        i.hsnCode(),
                        i.taxClass(),
                        i.gstRateBps(),
                        i.subtotalPaise(),
                        i.discountPaise(),
                        i.taxablePaise(),
                        i.cgstPaise(),
                        i.sgstPaise(),
                        i.utgstPaise(),
                        i.igstPaise(),
                        i.taxPaise(),
                        i.lineTotalPaise()))
                .toList();

        return new OrderInvoiceResponse(
                invoice.id(),
                invoice.orderId(),
                snap.path("orderDisplayNumber").asString(""),
                invoice.shipmentId(),
                invoice.type(),
                invoice.documentKind(),
                invoice.originalInvoiceId(),
                invoice.fiscalSeries(),
                invoice.invoiceNumber(),
                invoice.currency(),
                invoice.subtotalPaise(),
                invoice.discountPaise(),
                invoice.shippingPaise(),
                invoice.shippingDiscountPaise(),
                invoice.codFeePaise(),
                invoice.taxablePaise(),
                invoice.cgstPaise(),
                invoice.sgstPaise(),
                invoice.utgstPaise(),
                invoice.igstPaise(),
                invoice.taxPaise(),
                invoice.grandTotalPaise(),
                invoice.issuedAt(),
                invoice.pdfStatus(),
                invoice.pdfSha256(),
                invoice.pdfSizeBytes(),
                signed.url(),
                signed.expiresAt(),
                seller,
                billing,
                shipping,
                snap.path("placeOfSupplyStateCode").asString(""),
                snap.path("supplyType").asString(""),
                itemResponses);
    }

    private JsonNode parseSnapshot(String json) {
        try {
            return jsonMapper.readTree(json);
        } catch (RuntimeException ex) {
            return jsonMapper.createObjectNode();
        }
    }

    private static String deriveObjectKey(UUID tenantId, String fiscalSeries, UUID invoiceId) {
        return "tenants/" + tenantId + "/invoices/" + fiscalSeries + "/" + invoiceId + ".pdf";
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String safeErrorSummary(RuntimeException ex) {
        String base = ex.getClass().getSimpleName() + (ex.getMessage() == null ? "" : ": " + ex.getMessage());
        String cleaned = new String(base.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
                .replaceAll("[\\r\\n\\t]+", " ")
                .trim();
        return cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned;
    }
}
