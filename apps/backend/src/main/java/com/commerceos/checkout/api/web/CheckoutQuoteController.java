package com.commerceos.checkout.api.web;

import com.commerceos.checkout.application.CheckoutQuoteDtos.CheckoutQuoteResponse;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Storefront checkout quote endpoint supporting guest opaque-cookie carts and authenticated
 * shopper account carts with Origin, CSRF, rate-limit, and private no-store cache protections.
 */
@RestController
@RequestMapping("/api/v1/checkout")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Checkout Quote", description = "Server-authoritative 10-minute checkout quote calculation and persistence")
public class CheckoutQuoteController {

    private final CheckoutQuoteService quoteService;

    public CheckoutQuoteController(CheckoutQuoteService quoteService) {
        this.quoteService = Objects.requireNonNull(quoteService, "quoteService must not be null");
    }

    @PostMapping("/quote")
    @Operation(summary = "Calculate and persist an immutable 10-minute checkout quote")
    public ResponseEntity<CheckoutQuoteResponse> createQuote(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody CreateCheckoutQuoteRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CheckoutQuoteResponse response = quoteService.createQuote(actor, tenantId, request, httpRequest, httpResponse);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(response);
    }
}
