package com.commerceos.tenancy.api.web;

import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import com.commerceos.tenancy.application.MerchantDomainDtos.DisconnectCustomDomainRequest;
import com.commerceos.tenancy.application.MerchantDomainDtos.DisconnectDomainResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.DomainVerificationResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.RegisterCustomDomainRequest;
import com.commerceos.tenancy.application.MerchantDomainDtos.RegisteredCustomDomainResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.TenantDomainListResponse;
import com.commerceos.tenancy.application.MerchantDomainDtos.TenantDomainResponse;
import com.commerceos.tenancy.application.MerchantDomainService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant workspace REST endpoints for permanent subdomain visibility and custom domain lifecycle
 * management ({@code /api/v1/merchant/domains}).
 */
@RestController
@RequestMapping("/api/v1/merchant/domains")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Domains", description = "Tenant-scoped permanent subdomain and custom domain lifecycle")
public class MerchantDomainController {

    private final MerchantDomainService domainService;

    public MerchantDomainController(MerchantDomainService domainService) {
        this.domainService = Objects.requireNonNull(domainService, "domainService must not be null");
    }

    @GetMapping
    @Operation(summary = "List permanent platform subdomain and custom domains for the active workspace")
    public ResponseEntity<TenantDomainListResponse> listDomains(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        TenantDomainListResponse response = domainService.listDomains(actor, activeTenantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/{domainId}")
    @Operation(summary = "Get a single tenant-owned domain record without exposing verification digests")
    public ResponseEntity<TenantDomainResponse> getDomain(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID domainId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        TenantDomainResponse response = domainService.getDomain(actor, activeTenantId, domainId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PostMapping
    @Operation(summary = "Register a new custom domain (OWNER, fresh MFA step-up, fail-closed entitlement)")
    public ResponseEntity<RegisteredCustomDomainResponse> registerCustomDomain(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody RegisterCustomDomainRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        RegisteredCustomDomainResponse created =
                domainService.registerCustomDomain(actor, activeTenantId, request.hostname());
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.domain().version()))
                .body(created);
    }

    @PostMapping("/{domainId}/challenge/rotate")
    @Operation(summary = "Rotate the DNS TXT ownership challenge token (OWNER, MFA step-up, If-Match, rate-limited)")
    public ResponseEntity<RegisteredCustomDomainResponse> rotateChallenge(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @PathVariable UUID domainId,
            HttpServletRequest httpRequest) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        RegisteredCustomDomainResponse rotated =
                domainService.rotateChallenge(actor, activeTenantId, domainId, expectedVersion, httpRequest);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(rotated.domain().version()))
                .body(rotated);
    }

    @PostMapping("/{domainId}/verify")
    @Operation(summary = "Verify custom domain ownership via DNS TXT lookup (OWNER, MFA step-up, If-Match)")
    public ResponseEntity<DomainVerificationResponse> verifyDomainDns(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @PathVariable UUID domainId,
            HttpServletRequest httpRequest) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        DomainVerificationResponse verified =
                domainService.verifyCustomDomainDns(actor, activeTenantId, domainId, expectedVersion, httpRequest);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(verified.domain().version()))
                .body(verified);
    }

    @PostMapping("/{domainId}/disconnect")
    @Operation(summary = "Disconnect a custom domain immediately (OWNER, MFA step-up, If-Match; preserves subdomain)")
    public ResponseEntity<DisconnectDomainResponse> disconnectCustomDomain(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @PathVariable UUID domainId,
            @Valid @RequestBody(required = false) DisconnectCustomDomainRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        String reason = request != null ? request.reason() : null;
        DisconnectDomainResponse disconnected =
                domainService.disconnectCustomDomain(actor, activeTenantId, domainId, expectedVersion, reason);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(disconnected.domain().version()))
                .body(disconnected);
    }
}
