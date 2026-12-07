package com.commerceos.payments.api.web;

import com.commerceos.payments.application.PaymentDtos.PaymentVerificationResponse;
import com.commerceos.payments.application.PaymentDtos.VerifyPaymentRequest;
import com.commerceos.payments.application.PaymentVerificationService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Storefront payment verification endpoint and narrow third-party Razorpay redirect callback
 * handler emitting open-redirect-safe {@code 303 See Other} responses.
 */
@RestController
@RequestMapping("/api/v1/payments")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Payment Verification", description = "Razorpay signature verification and redirect callback handling")
public class PaymentVerificationController {

    private final PaymentVerificationService paymentVerificationService;

    public PaymentVerificationController(PaymentVerificationService paymentVerificationService) {
        this.paymentVerificationService =
                Objects.requireNonNull(paymentVerificationService, "paymentVerificationService must not be null");
    }

    @PostMapping("/verify")
    @Operation(summary = "Verify a completed Razorpay Checkout payment against gateway signature and server state")
    public ResponseEntity<PaymentVerificationResponse> verifyPayment(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody VerifyPaymentRequest request,
            HttpServletRequest httpRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        PaymentVerificationResponse response =
                paymentVerificationService.verifyCheckoutPaymentHttp(actor, tenantId, request, httpRequest);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(response);
    }

    @PostMapping(value = "/callback/{attemptId}", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    @Operation(
            summary =
                    "Handle Razorpay hosted checkout browser callback form POST and redirect 303 to verified storefront origin")
    public ResponseEntity<Void> handleRazorpayCallback(
            @PathVariable UUID attemptId,
            @RequestParam MultiValueMap<String, String> formParams,
            HttpServletRequest httpRequest) {
        TenantContext context = TenantContextHolder.requireCurrent();
        URI redirectUri = paymentVerificationService.handleCallbackHttp(
                context.tenantId(), context.canonicalOrigin(), attemptId, formParams, httpRequest);
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(redirectUri)
                .cacheControl(CacheControl.noStore().cachePrivate())
                .build();
    }
}
