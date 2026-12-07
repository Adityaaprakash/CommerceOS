package com.commerceos.payments.api.web;

import com.commerceos.payments.application.PaymentDtos.InitiatePaymentRequest;
import com.commerceos.payments.application.PaymentDtos.PaymentAttemptResponse;
import com.commerceos.payments.application.PaymentInitiationService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Storefront REST controller for initiating or reusing a durable, leased Razorpay checkout
 * payment attempt for an owning customer or guest order.
 */
@RestController
@RequestMapping("/api/v1/checkout/orders")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Checkout Payments", description = "Storefront checkout payment attempt initiation and gateway handshake")
public class CheckoutPaymentController {

    private final PaymentInitiationService paymentInitiationService;

    public CheckoutPaymentController(PaymentInitiationService paymentInitiationService) {
        this.paymentInitiationService =
                Objects.requireNonNull(paymentInitiationService, "paymentInitiationService must not be null");
    }

    @PostMapping("/{orderId}/payment-attempts")
    @Operation(summary = "Initiate or reuse a leased Razorpay checkout payment attempt for a pending prepaid order")
    public ResponseEntity<PaymentAttemptResponse> initiatePaymentAttempt(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @PathVariable UUID orderId,
            @Valid @RequestBody(required = false) InitiatePaymentRequest request,
            HttpServletRequest httpRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        PaymentAttemptResponse response =
                paymentInitiationService.initiateHttp(actor, tenantId, orderId, httpRequest, idempotencyKey);
        if (response.reusedExistingAttempt() || response.idempotentReplay()) {
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore().cachePrivate())
                    .body(response);
        }
        return ResponseEntity.created(URI.create("/api/v1/checkout/orders/" + orderId + "/status"))
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(response);
    }
}
