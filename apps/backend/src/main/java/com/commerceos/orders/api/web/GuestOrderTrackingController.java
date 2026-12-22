package com.commerceos.orders.api.web;

import com.commerceos.orders.application.GuestOrderTrackingService;
import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderDetailResponse;
import com.commerceos.orders.application.ShopperOrderDtos.TrackingChallengeRequest;
import com.commerceos.orders.application.ShopperOrderDtos.TrackingChallengeResponse;
import com.commerceos.orders.application.ShopperOrderDtos.TrackingVerifyRequest;
import com.commerceos.orders.application.ShopperOrderQueryService;
import com.commerceos.shared.tenancy.TenantContextHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Non-enumerating OTP verification and scoped guest order tracking endpoints. */
@RestController
@RequestMapping("/api/v1/track")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Guest Order Tracking", description = "Verified OTP challenge and scoped guest order access")
public class GuestOrderTrackingController {

    private final GuestOrderTrackingService trackingService;
    private final ShopperOrderQueryService orderQueryService;
    private final OrderPaymentAccessPort orderPaymentAccessPort;

    public GuestOrderTrackingController(
            GuestOrderTrackingService trackingService,
            ShopperOrderQueryService orderQueryService,
            OrderPaymentAccessPort orderPaymentAccessPort) {
        this.trackingService = Objects.requireNonNull(trackingService, "trackingService must not be null");
        this.orderQueryService = Objects.requireNonNull(orderQueryService, "orderQueryService must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
    }

    @PostMapping("/challenges")
    @Operation(summary = "Initiate a non-enumerating 6-digit OTP verification challenge for a guest order")
    public ResponseEntity<TrackingChallengeResponse> requestChallenge(
            @Valid @RequestBody TrackingChallengeRequest request, HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.accepted()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(trackingService.requestChallenge(tenantId, request, servletRequest));
    }

    @PostMapping("/verify")
    @Operation(summary = "Verify a single-use tracking OTP and issue a scoped HttpOnly guest order cookie")
    public ResponseEntity<ShopperOrderDetailResponse> verifyChallenge(
            @Valid @RequestBody TrackingVerifyRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(trackingService.verifyChallenge(tenantId, request, servletRequest, servletResponse));
    }

    @GetMapping("/orders/{orderId}")
    @Operation(summary = "Retrieve immutable order details using a verified scoped guest order cookie")
    public ResponseEntity<ShopperOrderDetailResponse> getTrackedGuestOrder(
            @PathVariable UUID orderId, HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(orderQueryService.getAuthorizedOrderDetail(
                        null, tenantId, orderId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest)));
    }
}
