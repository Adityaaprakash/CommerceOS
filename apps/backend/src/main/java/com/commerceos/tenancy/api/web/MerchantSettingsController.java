package com.commerceos.tenancy.api.web;

import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import com.commerceos.tenancy.application.TenantSettingsDtos.MerchantSettingsResponse;
import com.commerceos.tenancy.application.TenantSettingsDtos.UpdateMerchantSettingsRequest;
import com.commerceos.tenancy.application.TenantSettingsService;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant workspace REST endpoints for store and India GST settings ({@code /api/v1/merchant/settings}).
 */
@RestController
@RequestMapping("/api/v1/merchant/settings")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Settings", description = "Tenant-scoped store profile and India GST registration settings")
public class MerchantSettingsController {

    private final TenantSettingsService settingsService;

    public MerchantSettingsController(TenantSettingsService settingsService) {
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService must not be null");
    }

    @GetMapping
    @Operation(summary = "Retrieve tenant workspace and India GST registration settings")
    public ResponseEntity<MerchantSettingsResponse> getSettings(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        MerchantSettingsResponse response = settingsService.getSettings(actor, activeTenantId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PatchMapping
    @Operation(summary = "Update tenant workspace and India GST registration settings (requires If-Match)")
    public ResponseEntity<MerchantSettingsResponse> updateSettings(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateMerchantSettingsRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        MerchantSettingsResponse updated =
                settingsService.updateSettings(actor, activeTenantId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
