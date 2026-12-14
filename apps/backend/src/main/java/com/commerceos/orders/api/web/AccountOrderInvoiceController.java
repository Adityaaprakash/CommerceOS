package com.commerceos.orders.api.web;

import com.commerceos.orders.application.OrderCreditNoteDtos.OrderCreditNoteListResponse;
import com.commerceos.orders.application.OrderCreditNoteService;
import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceListResponse;
import com.commerceos.orders.application.OrderInvoiceDtos.OrderInvoiceResponse;
import com.commerceos.orders.application.OrderInvoiceService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated shopper REST endpoints for retrieving issued invoices and short-lived private
 * signed PDF URLs for customer-owned orders under {@code /api/v1/account/orders}.
 */
@RestController
@RequestMapping("/api/v1/account/orders")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Shopper Order Invoices", description = "Customer-owned dispatched order invoice access")
public class AccountOrderInvoiceController {

    private final OrderInvoiceService invoiceService;
    private final OrderCreditNoteService creditNoteService;

    public AccountOrderInvoiceController(OrderInvoiceService invoiceService, OrderCreditNoteService creditNoteService) {
        this.invoiceService = Objects.requireNonNull(invoiceService, "invoiceService must not be null");
        this.creditNoteService = Objects.requireNonNull(creditNoteService, "creditNoteService must not be null");
    }

    @GetMapping("/{orderId}/invoice")
    @Operation(summary = "Retrieve dispatched invoice and short-lived signed PDF download URL for an owned order")
    public ResponseEntity<OrderInvoiceResponse> getShopperOrderInvoice(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            @RequestParam(value = "shipmentId", required = false) UUID shipmentId) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        OrderInvoiceResponse response = invoiceService.getShopperOrderInvoice(actor, tenantId, orderId, shipmentId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/{orderId}/invoices")
    @Operation(summary = "List all sequential dispatch invoices issued for a customer-owned order")
    public ResponseEntity<OrderInvoiceListResponse> listShopperOrderInvoices(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID orderId) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        OrderInvoiceListResponse response = invoiceService.listShopperOrderInvoices(actor, tenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/{orderId}/credit-notes")
    @Operation(summary = "List reconciled credit notes and signed PDF download URLs for a customer-owned order")
    public ResponseEntity<OrderCreditNoteListResponse> listShopperOrderCreditNotes(
            @AuthenticationPrincipal AuthenticatedActor actor, @PathVariable UUID orderId) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        OrderCreditNoteListResponse response = creditNoteService.listShopperOrderCreditNotes(actor, tenantId, orderId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
