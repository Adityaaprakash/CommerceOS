package com.commerceos.fulfilment.api.web;

import com.commerceos.fulfilment.application.MerchantShippingConnectionService;
import com.commerceos.fulfilment.application.MerchantShippingDtos.ConfigureShippingConnectionRequest;
import com.commerceos.fulfilment.application.MerchantShippingDtos.ShippingConnectionListResponse;
import com.commerceos.fulfilment.application.MerchantShippingDtos.ShippingConnectionTestResponse;
import com.commerceos.fulfilment.application.MerchantShippingDtos.ShippingConnectionView;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Step-up MFA and RBAC-enforced merchant REST endpoints for viewing, configuring, rotating,
 * validating, and disabling courier shipping connections without ever exposing raw credentials.
 */
@RestController
@RequestMapping("/api/v1/merchant/integrations/shipping")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Shipping Integrations",
        description = "Encrypted merchant courier configuration and health verification")
public class MerchantShippingConnectionController {

    private final MerchantShippingConnectionService connectionService;

    public MerchantShippingConnectionController(MerchantShippingConnectionService connectionService) {
        this.connectionService = Objects.requireNonNull(connectionService, "connectionService must not be null");
    }

    @GetMapping
    @Operation(summary = "List masked merchant shipping provider connections for the workspace")
    public ResponseEntity<ShippingConnectionListResponse> listConnections(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShippingConnectionListResponse response = connectionService.listConnections(actor, activeTenantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/{connectionId}")
    @Operation(summary = "Retrieve a single masked merchant shipping connection with ETag version")
    public ResponseEntity<ShippingConnectionView> getConnection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID connectionId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShippingConnectionView view = connectionService.getConnection(actor, activeTenantId, connectionId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(view.version()))
                .body(view);
    }

    @PutMapping
    @Operation(
            summary = "Create or rotate an active TEST or LIVE shipping connection (If-Match required when rotating)")
    public ResponseEntity<ShippingConnectionView> upsertOrRotateConnection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = false)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody ConfigureShippingConnectionRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        Long expectedVersion = parseIfMatchVersion(ifMatch, false);
        ShippingConnectionView view =
                connectionService.configureOrRotateConnection(actor, activeTenantId, request, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(view.version()))
                .body(view);
    }

    @PostMapping("/test")
    @Operation(summary = "Validate the active TEST or LIVE shipping credentials outside DB transactions")
    public ResponseEntity<ShippingConnectionTestResponse> testActiveConnection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "mode", defaultValue = "TEST") ShippingMode mode) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        ShippingConnectionTestResponse response = connectionService.testActiveConnection(actor, activeTenantId, mode);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/{connectionId}/disable")
    @Operation(
            summary = "Disable a shipping connection when no unresolved external operations remain (requires If-Match)")
    public ResponseEntity<ShippingConnectionView> disableConnection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID connectionId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        Long expectedVersion = parseIfMatchVersion(ifMatch, true);
        ShippingConnectionView view =
                connectionService.disableConnection(actor, activeTenantId, connectionId, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(view.version()))
                .body(view);
    }

    private static Long parseIfMatchVersion(String rawHeader, boolean required) {
        if (rawHeader == null || rawHeader.isBlank()) {
            if (required) {
                throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "If-Match ETag header is required.");
            }
            return null;
        }
        String token = rawHeader.trim();
        if (token.startsWith("W/")) {
            token = token.substring(2).trim();
        }
        if (token.length() >= 2 && token.startsWith("\"") && token.endsWith("\"")) {
            token = token.substring(1, token.length() - 1).trim();
        }
        try {
            long version = Long.parseLong(token);
            if (version < 1) {
                throw new NumberFormatException("Version must be >= 1");
            }
            return version;
        } catch (NumberFormatException ex) {
            throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Invalid If-Match version header.");
        }
    }
}
