package com.commerceos.checkout.api.web;

import com.commerceos.checkout.application.CouponDtos.CouponPageResponse;
import com.commerceos.checkout.application.CouponDtos.CouponResponse;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponDtos.UpdateCouponRequest;
import com.commerceos.checkout.application.CouponService;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponStatus;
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
 * Merchant REST endpoints for tenant-scoped coupons and relational promotion rules under
 * {@code /api/v1/merchant/coupons}.
 */
@RestController
@RequestMapping("/api/v1/merchant/coupons")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Merchant Coupons", description = "Tenant-scoped coupons, promotion rules, caps, and usage summaries")
public class MerchantCouponController {

    private final CouponService couponService;

    public MerchantCouponController(CouponService couponService) {
        this.couponService = Objects.requireNonNull(couponService, "couponService must not be null");
    }

    @GetMapping
    @Operation(summary = "List tenant-scoped coupons with bounded keyset pagination, filters, and usage summaries")
    public ResponseEntity<CouponPageResponse> listCoupons(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @RequestParam(value = "status", required = false) CouponStatus status,
            @RequestParam(value = "discountType", required = false) CouponDiscountType discountType,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        CouponPageResponse response =
                couponService.listCoupons(actor, activeTenantId, status, discountType, query, cursor, limit);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }

    @PostMapping
    @Operation(summary = "Create a tenant-scoped coupon definition and promotion rules")
    public ResponseEntity<CouponResponse> createCoupon(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @Valid @RequestBody CreateCouponRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        CouponResponse created = couponService.createCoupon(actor, activeTenantId, request);
        return ResponseEntity.created(URI.create("/api/v1/merchant/coupons/" + created.id()))
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(created.version()))
                .body(created);
    }

    @GetMapping("/{couponId}")
    @Operation(summary = "Retrieve a single tenant-scoped coupon with promotion rules, counter summary, and ETag")
    public ResponseEntity<CouponResponse> getCoupon(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID couponId) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        CouponResponse response = couponService.getCoupon(actor, activeTenantId, couponId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(response.version()))
                .body(response);
    }

    @PatchMapping("/{couponId}")
    @Operation(summary = "Update coupon metadata, rules, caps, or lifecycle status (requires If-Match)")
    public ResponseEntity<CouponResponse> updateCoupon(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Parameter(in = ParameterIn.HEADER, name = "X-Tenant-Id", required = true) @RequestHeader("X-Tenant-Id")
                    UUID tenantId,
            @PathVariable UUID couponId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateCouponRequest request) {
        UUID activeTenantId = TenantRequestHeaders.assertMatchingBoundTenant(tenantId);
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        CouponResponse updated = couponService.updateCoupon(actor, activeTenantId, couponId, expectedVersion, request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .eTag(Long.toString(updated.version()))
                .body(updated);
    }
}
