package com.commerceos.checkout.api.web;

import com.commerceos.checkout.application.ShippingZoneDtos.CreateShippingZoneRequest;
import com.commerceos.checkout.application.ShippingZoneDtos.ShippingZonePageResponse;
import com.commerceos.checkout.application.ShippingZoneDtos.ShippingZoneResponse;
import com.commerceos.checkout.application.ShippingZoneDtos.UpdateShippingZoneRequest;
import com.commerceos.checkout.application.ShippingZoneService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.web.TenantRequestHeaders;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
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

@RestController
@RequestMapping("/api/v1/merchant/shipping-zones")
public class MerchantShippingZoneController {
    private final ShippingZoneService service;

    public MerchantShippingZoneController(ShippingZoneService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<ShippingZonePageResponse> list(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(service.list(actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), cursor, limit));
    }

    @PostMapping
    public ResponseEntity<ShippingZoneResponse> create(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @Valid @RequestBody CreateShippingZoneRequest request) {
        var item = service.create(actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/shipping-zones/" + item.id()))
                .eTag(Long.toString(item.version()))
                .cacheControl(CacheControl.noStore())
                .body(item);
    }

    @GetMapping("/{id}")
    public ResponseEntity<ShippingZoneResponse> get(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID id) {
        var item = service.get(actor, TenantRequestHeaders.assertMatchingBoundTenant(tenantId), id);
        return ResponseEntity.ok()
                .eTag(Long.toString(item.version()))
                .cacheControl(CacheControl.noStore())
                .body(item);
    }

    @PatchMapping("/{id}")
    public ResponseEntity<ShippingZoneResponse> update(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader("X-Tenant-Id") UUID tenantId,
            @PathVariable UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @Valid @RequestBody UpdateShippingZoneRequest request) {
        var item = service.update(
                actor,
                TenantRequestHeaders.assertMatchingBoundTenant(tenantId),
                id,
                TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch),
                request);
        return ResponseEntity.ok()
                .eTag(Long.toString(item.version()))
                .cacheControl(CacheControl.noStore())
                .body(item);
    }
}
