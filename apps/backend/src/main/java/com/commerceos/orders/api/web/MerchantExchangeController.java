package com.commerceos.orders.api.web;

import com.commerceos.orders.application.OrderExchangeDtos.ExchangeResponse;
import com.commerceos.orders.application.OrderExchangeService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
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
import org.springframework.web.bind.annotation.RestController;

/** Merchant read endpoints for equal-price exchanges and linked replacement orders. */
@RestController
@RequestMapping("/api/v1/merchant/exchanges")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Exchanges", description = "Inspect equal-price return exchanges and replacement orders")
public class MerchantExchangeController {

    private final OrderExchangeService exchangeService;

    public MerchantExchangeController(OrderExchangeService exchangeService) {
        this.exchangeService = Objects.requireNonNull(exchangeService, "exchangeService must not be null");
    }

    @GetMapping
    @Operation(summary = "List exchange records in the current workspace")
    public ResponseEntity<List<ExchangeResponse>> list(
            @AuthenticationPrincipal AuthenticatedActor actor, @RequestHeader("X-Tenant-Id") UUID tenantId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exchangeService.merchantList(actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId)));
    }

    @GetMapping("/{exchangeId}")
    @Operation(summary = "Read a tenant exchange record")
    public ResponseEntity<ExchangeResponse> get(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID exchangeId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(exchangeService.merchantGet(
                        actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), exchangeId));
    }
}
