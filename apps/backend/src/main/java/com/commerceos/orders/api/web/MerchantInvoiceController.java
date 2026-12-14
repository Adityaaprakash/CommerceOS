package com.commerceos.orders.api.web;

import com.commerceos.orders.application.OrderCreditNoteDtos.OrderCreditNoteListResponse;
import com.commerceos.orders.application.OrderCreditNoteService;
import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceListResponse;
import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceResponse;
import com.commerceos.orders.application.OrderInvoiceService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * RBAC-enforced merchant REST endpoints for dispatched invoice inspection and private signed PDF
 * downloads under {@code /api/v1/merchant}.
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Invoices", description = "Immutable financial invoice retrieval and signed PDF downloads")
public class MerchantInvoiceController {

    private final OrderInvoiceService invoiceService;
    private final OrderCreditNoteService creditNoteService;

    public MerchantInvoiceController(OrderInvoiceService invoiceService, OrderCreditNoteService creditNoteService) {
        this.invoiceService = Objects.requireNonNull(invoiceService, "invoiceService must not be null");
        this.creditNoteService = Objects.requireNonNull(creditNoteService, "creditNoteService must not be null");
    }

    @GetMapping("/orders/{orderId}/invoice")
    @Operation(summary = "Retrieve dispatched invoice and short-lived private PDF URL for an order")
    public ResponseEntity<OrderInvoiceResponse> getOrderInvoice(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId,
            @RequestParam(value = "shipmentId", required = false) UUID shipmentId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        OrderInvoiceResponse response =
                invoiceService.getMerchantOrderInvoice(actor, activeTenantId, orderId, shipmentId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/orders/{orderId}/invoices")
    @Operation(summary = "List all sequential dispatch invoices issued for an order")
    public ResponseEntity<OrderInvoiceListResponse> listOrderInvoices(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        OrderInvoiceListResponse response = invoiceService.listMerchantOrderInvoices(actor, activeTenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/invoices/{invoiceId}")
    @Operation(summary = "Retrieve an immutable tenant invoice by ID with fresh private signed PDF URL")
    public ResponseEntity<OrderInvoiceResponse> getInvoiceById(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID invoiceId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        OrderInvoiceResponse response = invoiceService.getMerchantInvoiceById(actor, activeTenantId, invoiceId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/orders/{orderId}/credit-notes")
    @Operation(summary = "List reconciled credit notes, original invoice balances, and signed PDFs for an order")
    public ResponseEntity<OrderCreditNoteListResponse> listOrderCreditNotes(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID orderId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        OrderCreditNoteListResponse response =
                creditNoteService.listMerchantOrderCreditNotes(actor, activeTenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/credit-notes/{creditNoteId}")
    @Operation(summary = "Retrieve an immutable credit note by ID with fresh private signed PDF URL")
    public ResponseEntity<OrderInvoiceResponse> getCreditNoteById(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID creditNoteId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        OrderInvoiceResponse response =
                creditNoteService.getMerchantCreditNoteById(actor, activeTenantId, creditNoteId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
