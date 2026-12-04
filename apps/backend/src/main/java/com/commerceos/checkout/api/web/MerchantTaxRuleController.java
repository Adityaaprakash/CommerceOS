package com.commerceos.checkout.api.web;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.TaxRuleDtos.CreateTaxRuleRequest;
import com.commerceos.checkout.application.TaxRuleDtos.TaxRulePageResponse;
import com.commerceos.checkout.application.TaxRuleDtos.TaxRuleResponse;
import com.commerceos.checkout.application.TaxRuleDtos.UpdateTaxRuleRequest;
import com.commerceos.checkout.application.TaxRuleService;
import com.commerceos.checkout.domain.TaxRuleStatus;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant REST endpoints for tenant-scoped India GST tax rules under {@code /api/v1/merchant/tax-rules}.
 */
@RestController
@RequestMapping("/api/v1/merchant/tax-rules")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Tax Rules", description = "Tenant-scoped India GST tax rate rules and lifecycle management")
public class MerchantTaxRuleController {

    private final TaxRuleService taxRuleService;

    public MerchantTaxRuleController(TaxRuleService taxRuleService) {
        this.taxRuleService = Objects.requireNonNull(taxRuleService, "taxRuleService must not be null");
    }

    @GetMapping
    @Operation(summary = "List tenant-scoped GST tax rules with keyset pagination and filters")
    public ResponseEntity<TaxRulePageResponse> listTaxRules(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "taxClass", required = false) ProductTaxClass taxClass,
            @RequestParam(value = "status", required = false) TaxRuleStatus status,
            @RequestParam(value = "hsnCode", required = false) String hsnCode,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        TaxRulePageResponse response =
                taxRuleService.listTaxRules(actor, activeTenantId, taxClass, status, hsnCode, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping
    @Operation(summary = "Create a tenant-scoped India GST tax rule")
    public ResponseEntity<TaxRuleResponse> createTaxRule(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateTaxRuleRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        TaxRuleResponse created = taxRuleService.createTaxRule(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/tax-rules/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{taxRuleId}")
    @Operation(summary = "Retrieve a single tenant-scoped GST tax rule with current ETag version")
    public ResponseEntity<TaxRuleResponse> getTaxRule(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID taxRuleId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        TaxRuleResponse response = taxRuleService.getTaxRule(actor, activeTenantId, taxRuleId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PatchMapping("/{taxRuleId}")
    @Operation(summary = "Update, end-date, activate, or archive a tenant-scoped GST tax rule (requires If-Match)")
    public ResponseEntity<TaxRuleResponse> updateTaxRule(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID taxRuleId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateTaxRuleRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        TaxRuleResponse updated =
                taxRuleService.updateTaxRule(actor, activeTenantId, taxRuleId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
