package com.commerceos.orders.application;

import com.commerceos.orders.application.ShopperOrderDtos.ShopperOrderDetailResponse;
import com.commerceos.orders.application.ShopperOrderDtos.TrackingChallengeRequest;
import com.commerceos.orders.application.ShopperOrderDtos.TrackingChallengeResponse;
import com.commerceos.orders.application.ShopperOrderDtos.TrackingVerifyRequest;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderOwnershipType;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Verifies guest order ownership via non-enumerating email OTP challenge and issues a scoped,
 * short-lived {@code HttpOnly} guest order cookie without exposing plaintext OTPs or order details.
 */
@Service
public class GuestOrderTrackingService {

    private static final int CHALLENGE_MAX_PER_WINDOW = 5;
    private static final int VERIFY_MAX_PER_WINDOW = 10;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(15);
    private static final int RESEND_COOLDOWN_SECONDS = 60;
    private static final int MAX_RETAINED_TOKENS = 8;
    private static final String GENERIC_CHALLENGE_MSG =
            "If a matching guest order exists, a 6-digit verification code has been sent to that email address.";

    private final OrderJdbcRepository orderRepository;
    private final ShopperOrderQueryService orderQueryService;
    private final GuestTrackingGrantStore grantStore;
    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final PublicRateLimiter rateLimiter;
    private final ObjectProvider<EmailProviderPort> emailProvider;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ObjectMapper objectMapper;
    private final boolean secureCookie;
    private final String sameSite;

    public GuestOrderTrackingService(
            OrderJdbcRepository orderRepository,
            ShopperOrderQueryService orderQueryService,
            GuestTrackingGrantStore grantStore,
            OrderPaymentAccessPort orderPaymentAccessPort,
            PublicRateLimiter rateLimiter,
            ObjectProvider<EmailProviderPort> emailProvider,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectMapper objectMapper,
            @Value("${commerceos.auth.cookie.secure:true}") boolean secureCookie,
            @Value("${commerceos.auth.cookie.same-site:Lax}") String sameSite) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.orderQueryService = Objects.requireNonNull(orderQueryService, "orderQueryService must not be null");
        this.grantStore = Objects.requireNonNull(grantStore, "grantStore must not be null");
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.emailProvider = Objects.requireNonNull(emailProvider, "emailProvider must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.secureCookie = secureCookie;
        this.sameSite = (sameSite == null || sameSite.isBlank()) ? "Lax" : sameSite;
    }

    public TrackingChallengeResponse requestChallenge(
            UUID tenantId, TrackingChallengeRequest request, HttpServletRequest servletRequest) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        rateLimiter.checkTenantIpLimit(
                "track-challenge",
                tenantId,
                servletRequest,
                CHALLENGE_MAX_PER_WINDOW,
                RATE_LIMIT_WINDOW,
                OutagePolicy.FAIL_CLOSED);

        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        String normalizedOrderNumber = request.orderNumber().trim();

        Optional<Order> matched = findMatchingGuestOrder(tenantId, normalizedOrderNumber, normalizedEmail);
        if (matched.isPresent()) {
            Order order = matched.get();
            if (grantStore.tryAcquireCooldown(tenantId, order.id())) {
                String rawOtp = grantStore.generateSixDigitOtp();
                grantStore.storeOtpChallenge(tenantId, order.id(), normalizedEmail, rawOtp);
                EmailProviderPort mail = emailProvider.getIfAvailable();
                if (mail != null) {
                    mail.send(new EmailDispatchRequest(
                            "guest_order_tracking_otp",
                            normalizedEmail,
                            null,
                            null,
                            null,
                            "Order tracking verification code",
                            "Your one-time verification code for order "
                                    + order.displayNumber().value()
                                    + " is "
                                    + rawOtp
                                    + ". It expires in 10 minutes.",
                            null,
                            "track-otp:" + order.id() + ":" + System.currentTimeMillis(),
                            MDC.get("correlationId"),
                            Map.of("orderNumber", order.displayNumber().value())));
                }
            }
        }
        return new TrackingChallengeResponse(true, GENERIC_CHALLENGE_MSG, RESEND_COOLDOWN_SECONDS);
    }

    public ShopperOrderDetailResponse verifyChallenge(
            UUID tenantId,
            TrackingVerifyRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        rateLimiter.checkTenantIpLimit(
                "track-verify",
                tenantId,
                servletRequest,
                VERIFY_MAX_PER_WINDOW,
                RATE_LIMIT_WINDOW,
                OutagePolicy.FAIL_CLOSED);

        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        String normalizedOrderNumber = request.orderNumber().trim();

        Order order = findMatchingGuestOrder(tenantId, normalizedOrderNumber, normalizedEmail)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.VALIDATION_FAILED, "Verification code is invalid or expired."));

        boolean ok = grantStore.verifyAndConsumeOtp(
                tenantId, order.id(), normalizedEmail, request.code().trim());
        if (!ok) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Verification code is invalid or expired.");
        }

        String rawToken = grantStore.issueTrackingGrant(tenantId, order.id());
        appendGuestOrderCookie(servletRequest, servletResponse, rawToken);
        return orderQueryService.buildOrderDetail(tenantId, order);
    }

    private Optional<Order> findMatchingGuestOrder(UUID tenantId, String orderNumber, String normalizedEmail) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<Order> opt = orderRepository.findByDisplayNumber(tenantId, orderNumber);
            if (opt.isEmpty()) {
                return Optional.empty();
            }
            Order order = opt.get();
            if (order.ownershipType() != OrderOwnershipType.GUEST || order.anonymizedAt() != null) {
                return Optional.empty();
            }
            String storedEmail = extractNormalizedEmail(order.contactSnapshotJson());
            if (storedEmail == null || storedEmail.isBlank()) {
                return Optional.empty();
            }
            boolean emailMatch = MessageDigest.isEqual(
                    storedEmail.getBytes(StandardCharsets.UTF_8), normalizedEmail.getBytes(StandardCharsets.UTF_8));
            return emailMatch ? Optional.of(order) : Optional.empty();
        });
    }

    private String extractNormalizedEmail(String contactSnapshotJson) {
        try {
            JsonNode node = objectMapper.readTree(contactSnapshotJson);
            JsonNode emailNode = node.get("email");
            if (emailNode == null || emailNode.isNull()) {
                return null;
            }
            return emailNode.asString().trim().toLowerCase(Locale.ROOT);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void appendGuestOrderCookie(HttpServletRequest request, HttpServletResponse response, String freshToken) {
        String cookieName = secureCookie ? "__Host-cos_guest_order" : "cos_guest_order";
        List<String> merged = new ArrayList<>();
        merged.add(freshToken);
        for (String existing : orderPaymentAccessPort.readGuestOrderTokens(request)) {
            if (!freshToken.equals(existing) && merged.size() < MAX_RETAINED_TOKENS) {
                merged.add(existing);
            }
        }
        ResponseCookie cookie = ResponseCookie.from(cookieName, String.join(".", merged))
                .httpOnly(true)
                .secure(secureCookie)
                .path("/")
                .sameSite(sameSite)
                .maxAge(GuestTrackingGrantStore.TRACKING_GRANT_TTL)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
