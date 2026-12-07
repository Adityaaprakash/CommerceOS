package com.commerceos.payments.api.web;

import com.commerceos.payments.application.MerchantPaymentConnectionService;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.MerchantPaymentDtos.PaymentConnectionListResponse;
import com.commerceos.payments.application.MerchantPaymentDtos.PaymentConnectionTestResponse;
import com.commerceos.payments.application.MerchantPaymentDtos.PaymentConnectionView;
import com.commerceos.payments.domain.PaymentMode;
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
 * testing, and disabling Razorpay payment connections without ever exposing raw key secrets.
 */
@RestController
@RequestMapping("/api/v1/merchant/integrations/payments")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Merchant Payment Integrations",
        description = "Encrypted merchant gateway configuration and health verification")
public class MerchantPaymentIntegrationController {

    private final MerchantPaymentConnectionService connectionService;

    public MerchantPaymentIntegrationController(MerchantPaymentConnectionService connectionService) {
        this.connectionService = Objects.requireNonNull(connectionService, "connectionService must not be null");
    }

    @GetMapping
    @Operation(summary = "List masked merchant payment gateway connections for the workspace")
    public ResponseEntity<PaymentConnectionListResponse> listConnections(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        PaymentConnectionListResponse response = connectionService.listConnections(actor, activeTenantId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @GetMapping("/{connectionId}")
    @Operation(summary = "Retrieve a single masked merchant payment gateway connection with ETag version")
    public ResponseEntity<PaymentConnectionView> getConnection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID connectionId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        PaymentConnectionView view = connectionService.getConnection(actor, activeTenantId, connectionId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(view.version()))
                .body(view);
    }

    @PutMapping
    @Operation(
            summary = "Create or rotate an active TEST or LIVE Razorpay connection (If-Match required when rotating)")
    public ResponseEntity<PaymentConnectionView> upsertOrRotateConnection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = false)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody ConfigurePaymentConnectionRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        Long expectedVersion = parseIfMatchVersion(ifMatch, false);
        PaymentConnectionView view =
                connectionService.configureOrRotateConnection(actor, activeTenantId, request, expectedVersion);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(view.version()))
                .body(view);
    }

    @PostMapping("/test")
    @Operation(summary = "Validate the active TEST or LIVE Razorpay credentials with a read-only gateway call")
    public ResponseEntity<PaymentConnectionTestResponse> testActiveConnection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "mode", defaultValue = "TEST") PaymentMode mode) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        PaymentConnectionTestResponse response = connectionService.testActiveConnection(actor, activeTenantId, mode);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping("/{connectionId}/disable")
    @Operation(summary = "Disable a payment connection when no unresolved payment attempts remain (requires If-Match)")
    public ResponseEntity<PaymentConnectionView> disableConnection(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID connectionId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        Long expectedVersion = parseIfMatchVersion(ifMatch, true);
        PaymentConnectionView view =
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
