package com.commerceos.platformops.api.web;

import com.commerceos.platformops.application.MerchantSubscriptionDtos.BillingInvoiceDownloadResponse;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.BillingInvoiceView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.InitiateSubscriptionChangeRequest;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.MerchantSubscriptionResponse;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.PlanCatalogItemView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.SubscriptionOperationResponse;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.SubscriptionRecoveryResponse;
import com.commerceos.platformops.application.MerchantSubscriptionInitiationService;
import com.commerceos.platformops.application.MerchantSubscriptionService;
import com.commerceos.platformops.application.SaasBillingInvoiceService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant SaaS subscription controller under {@code /api/v1/merchant/subscription}.
 * Platform subscription initiation stays pending until verified webhook/reconciliation confirmation.
 */
@RestController
@RequestMapping("/api/v1/merchant/subscription")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Subscription", description = "Tenant SaaS subscription, provisional plans, and billing terms")
public class MerchantSubscriptionController {

    private final MerchantSubscriptionService subscriptionService;
    private final MerchantSubscriptionInitiationService initiationService;
    private final SaasBillingInvoiceService invoiceService;

    public MerchantSubscriptionController(
            MerchantSubscriptionService subscriptionService,
            MerchantSubscriptionInitiationService initiationService,
            SaasBillingInvoiceService invoiceService) {
        this.subscriptionService = Objects.requireNonNull(subscriptionService, "subscriptionService must not be null");
        this.initiationService = Objects.requireNonNull(initiationService, "initiationService must not be null");
        this.invoiceService = Objects.requireNonNull(invoiceService, "invoiceService must not be null");
    }

    @GetMapping
    @Operation(summary = "Read the authenticated workspace's SaaS subscription, terms history, and plans (OWNER)")
    public ResponseEntity<MerchantSubscriptionResponse> getSubscription(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantSubscriptionResponse response = subscriptionService.getSubscription(actor, activeTenantId);
        return ResponseEntity.ok()
                .eTag("\"" + response.version() + "\"")
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    @GetMapping("/plans")
    @Operation(summary = "List authoritative server-controlled SaaS plan definitions (OWNER)")
    public ResponseEntity<List<PlanCatalogItemView>> listPlans(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        List<PlanCatalogItemView> plans = subscriptionService.listPlans(actor, activeTenantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(plans);
    }

    @PostMapping("/change-plan")
    @Operation(
            summary =
                    "Initiate an isolated platform SaaS subscription or plan change (OWNER + step-up MFA + Idempotency-Key)")
    public ResponseEntity<SubscriptionOperationResponse> changePlan(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true)
                    @RequestHeader(value = "Idempotency-Key", required = false)
                    String idempotencyKey,
            @Valid @RequestBody InitiateSubscriptionChangeRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        SubscriptionOperationResponse response =
                initiationService.initiatePlanChange(actor, activeTenantId, idempotencyKey, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/invoices")
    @Operation(summary = "List immutable tenant-scoped B2B SaaS subscription invoices (OWNER)")
    public ResponseEntity<List<BillingInvoiceView>> listInvoices(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(invoiceService.listInvoices(actor, activeTenantId, limit));
    }

    @GetMapping("/invoices/{invoiceId}/download")
    @Operation(summary = "Get a short-lived private presigned PDF download URL for a SaaS billing invoice (OWNER)")
    public ResponseEntity<BillingInvoiceDownloadResponse> downloadInvoice(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID invoiceId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(invoiceService.getInvoiceDownload(actor, activeTenantId, invoiceId));
    }

    @PostMapping("/recover")
    @Operation(
            summary =
                    "Trigger authoritative out-of-TX reconciliation for pending or ambiguous billing operations (OWNER + step-up MFA)")
    public ResponseEntity<SubscriptionRecoveryResponse> recoverSubscription(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(subscriptionService.recoverSubscription(actor, activeTenantId));
    }
}
