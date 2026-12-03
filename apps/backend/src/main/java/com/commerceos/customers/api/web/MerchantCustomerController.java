package com.commerceos.customers.api.web;

import com.commerceos.customers.application.CustomerDtos.MerchantCustomerDetailResponse;
import com.commerceos.customers.application.CustomerDtos.MerchantCustomerPageResponse;
import com.commerceos.customers.application.CustomerDtos.PrivacyRequestPageResponse;
import com.commerceos.customers.application.CustomerDtos.PrivacyRequestResponse;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.MerchantCustomerDirectoryService;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyRequestStatus;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant workspace REST endpoints for customer directory search/inspection and DPDP privacy
 * request queue management.
 */
@RestController
@RequestMapping("/api/v1/merchant")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Customers",
        description = "Tenant-scoped customer directory and DPDP privacy request administration")
public class MerchantCustomerController {

    private final MerchantCustomerDirectoryService directoryService;
    private final PrivacyRequestService privacyRequestService;

    public MerchantCustomerController(
            MerchantCustomerDirectoryService directoryService, PrivacyRequestService privacyRequestService) {
        this.directoryService = Objects.requireNonNull(directoryService, "directoryService must not be null");
        this.privacyRequestService =
                Objects.requireNonNull(privacyRequestService, "privacyRequestService must not be null");
    }

    @GetMapping("/customers")
    @Operation(summary = "Search and paginate tenant customers in the merchant directory (masked PII)")
    public ResponseEntity<MerchantCustomerPageResponse> listCustomers(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantCustomerPageResponse response =
                directoryService.listCustomers(actor, activeTenantId, query, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/customers/{customerId}")
    @Operation(summary = "Inspect operational merchant summary for a single tenant customer")
    public ResponseEntity<MerchantCustomerDetailResponse> getCustomer(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID customerId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantCustomerDetailResponse response = directoryService.getCustomer(actor, activeTenantId, customerId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @GetMapping("/privacy-requests")
    @Operation(summary = "List tenant DPDP privacy requests for authorized workspace operators")
    public ResponseEntity<PrivacyRequestPageResponse> listPrivacyRequests(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "status", required = false) PrivacyRequestStatus status,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        PrivacyRequestPageResponse response =
                privacyRequestService.listForMerchant(actor, activeTenantId, status, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/privacy-requests/{requestId}/process")
    @Operation(summary = "Complete or reject a DPDP privacy request (executes erasure cascade when DELETE completes)")
    public ResponseEntity<PrivacyRequestResponse> processPrivacyRequest(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID requestId,
            @Valid @RequestBody ProcessPrivacyRequest command) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        PrivacyRequestResponse response =
                privacyRequestService.processForMerchant(actor, activeTenantId, requestId, command);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Idempotent-Replay", Boolean.toString(response.idempotentReplay()))
                .eTag(Long.toString(response.version()))
                .body(response);
    }
}
