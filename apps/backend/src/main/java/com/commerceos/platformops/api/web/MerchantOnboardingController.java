package com.commerceos.platformops.api.web;

import com.commerceos.platformops.application.MerchantOnboardingDtos.MerchantOnboardingReadinessResponse;
import com.commerceos.platformops.application.MerchantOnboardingDtos.PublishStorefrontRequest;
import com.commerceos.platformops.application.MerchantOnboardingDtos.RunTestCheckoutRequest;
import com.commerceos.platformops.application.MerchantOnboardingDtos.StorefrontPublicationResponse;
import com.commerceos.platformops.application.MerchantOnboardingDtos.TestCheckoutResultResponse;
import com.commerceos.platformops.application.MerchantOnboardingService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant onboarding checklist and isolated TEST-mode checkout endpoints under
 * {@code /api/v1/merchant/onboarding}. Does NOT expose self-serve storefront publication (Phase 10A).
 */
@RestController
@RequestMapping("/api/v1/merchant/onboarding")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Onboarding",
        description = "Authoritative workspace readiness checklist and isolated TEST checkout runner")
public class MerchantOnboardingController {

    private final MerchantOnboardingService onboardingService;

    public MerchantOnboardingController(MerchantOnboardingService onboardingService) {
        this.onboardingService = Objects.requireNonNull(onboardingService, "onboardingService must not be null");
    }

    @GetMapping("/readiness")
    @Operation(summary = "Compute live onboarding readiness checklist and TEST checkout eligibility (OWNER)")
    public ResponseEntity<MerchantOnboardingReadinessResponse> getReadiness(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantOnboardingReadinessResponse response = onboardingService.getReadiness(actor, activeTenantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/test-checkout")
    @Operation(
            summary =
                    "Run an isolated TEST-mode checkout against verified TEST Razorpay credentials (OWNER + step-up MFA + Idempotency-Key)")
    public ResponseEntity<TestCheckoutResultResponse> runTestCheckout(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @Valid @RequestBody RunTestCheckoutRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        TestCheckoutResultResponse response =
                onboardingService.runIsolatedTestCheckout(actor, activeTenantId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/publish")
    @Operation(
            summary =
                    "Publish storefront after revalidating authoritative readiness, entitlement policy, and OWNER fresh MFA")
    public ResponseEntity<StorefrontPublicationResponse> publishStorefront(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @Valid @RequestBody(required = false) PublishStorefrontRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        StorefrontPublicationResponse response =
                onboardingService.publishStorefront(actor, activeTenantId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
