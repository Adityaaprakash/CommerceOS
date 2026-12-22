package com.commerceos.payments.api.web;

import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.payments.application.ShopperPaymentSummaryDtos.ShopperOrderPaymentSummaryResponse;
import com.commerceos.payments.application.ShopperPaymentSummaryDtos.ShopperRefundView;
import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.persistence.CodCollectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Shopper and verified-guest read-only endpoints for payment, COD, and refund status visibility. */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(name = "Shopper Order Payments", description = "Customer-owned payment, COD collection, and refund visibility")
public class AccountOrderPaymentController {

    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final PaymentTransactionJdbcRepository txRepository;
    private final CodCollectionJdbcRepository codRepository;
    private final RefundRecordJdbcRepository refundRepository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public AccountOrderPaymentController(
            OrderPaymentAccessPort orderPaymentAccessPort,
            PaymentTransactionJdbcRepository txRepository,
            CodCollectionJdbcRepository codRepository,
            RefundRecordJdbcRepository refundRepository,
            TenantTransactionExecutor tenantTxExecutor) {
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.txRepository = Objects.requireNonNull(txRepository, "txRepository must not be null");
        this.codRepository = Objects.requireNonNull(codRepository, "codRepository must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    @GetMapping("/api/v1/account/orders/{orderId}/payments")
    @Operation(summary = "Retrieve payment, COD collection, and refund status for an authenticated shopper order")
    public ResponseEntity<ShopperOrderPaymentSummaryResponse> getShopperPaymentSummary(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID orderId,
            HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(loadAuthorizedSummary(actor, tenantId, orderId, servletRequest));
    }

    @GetMapping("/api/v1/track/orders/{orderId}/payments")
    @Operation(summary = "Retrieve payment, COD collection, and refund status for a verified guest order cookie")
    public ResponseEntity<ShopperOrderPaymentSummaryResponse> getTrackedGuestPaymentSummary(
            @PathVariable UUID orderId, HttpServletRequest servletRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(loadAuthorizedSummary(null, tenantId, orderId, servletRequest));
    }

    private ShopperOrderPaymentSummaryResponse loadAuthorizedSummary(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, HttpServletRequest servletRequest) {
        orderPaymentAccessPort.authorizeOrderRead(
                actor, tenantId, orderId, orderPaymentAccessPort.readGuestOrderTokens(servletRequest));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<PaymentTransaction> txs = txRepository.findByOrderId(tenantId, orderId);
            Optional<CodCollection> codOpt = codRepository.findByOrderId(tenantId, orderId);
            List<RefundRecord> refunds = refundRepository.findByOrderId(tenantId, orderId);

            long capturedPaise = txs.stream()
                    .filter(t -> t.type() == PaymentTransactionType.CAPTURE)
                    .mapToLong(PaymentTransaction::amountPaise)
                    .sum();
            long refundedPaise = refunds.stream()
                    .filter(r -> r.status() == RefundStatus.SUCCEEDED)
                    .mapToLong(RefundRecord::amountPaise)
                    .sum();
            long pendingRefundPaise = refunds.stream()
                    .filter(r -> r.status() == RefundStatus.REQUESTED || r.status() == RefundStatus.SUBMITTED)
                    .mapToLong(RefundRecord::amountPaise)
                    .sum();

            String paymentStatus = resolvePaymentStatus(capturedPaise, refundedPaise, pendingRefundPaise, codOpt);
            List<ShopperRefundView> refundViews = refunds.stream()
                    .map(r -> new ShopperRefundView(
                            r.id(),
                            r.status(),
                            r.refundSourceType(),
                            r.returnRequestId(),
                            r.cancellationRequestId(),
                            r.amountPaise(),
                            r.currency(),
                            r.offlinePayoutRef() != null ? r.offlinePayoutRef() : r.providerRefundId(),
                            r.createdAt(),
                            r.resolvedAt()))
                    .toList();

            return new ShopperOrderPaymentSummaryResponse(
                    orderId,
                    paymentStatus,
                    capturedPaise,
                    refundedPaise,
                    pendingRefundPaise,
                    codOpt.map(CodCollection::status).orElse(null),
                    codOpt.map(CodCollection::expectedAmountPaise).orElse(null),
                    codOpt.map(CodCollection::collectedAmountPaise).orElse(null),
                    "INR",
                    refundViews);
        });
    }

    private static String resolvePaymentStatus(
            long capturedPaise, long refundedPaise, long pendingRefundPaise, Optional<CodCollection> codOpt) {
        if (codOpt.isPresent()) {
            return resolveCodPaymentStatus(codOpt.get(), refundedPaise, pendingRefundPaise);
        }
        return resolvePrepaidPaymentStatus(capturedPaise, refundedPaise, pendingRefundPaise);
    }

    private static String resolveCodPaymentStatus(CodCollection cod, long refundedPaise, long pendingRefundPaise) {
        long collected = cod.collectedAmountPaise() == null ? 0L : cod.collectedAmountPaise();
        if (collected > 0 && refundedPaise >= collected) {
            return "REFUNDED";
        }
        if (refundedPaise > 0) {
            return "PARTIALLY_REFUNDED";
        }
        if (pendingRefundPaise > 0) {
            return "REFUND_PENDING";
        }
        return "COD_" + cod.status().name();
    }

    private static String resolvePrepaidPaymentStatus(long capturedPaise, long refundedPaise, long pendingRefundPaise) {
        if (capturedPaise <= 0) {
            return "PENDING_PAYMENT";
        }
        if (refundedPaise >= capturedPaise) {
            return "REFUNDED";
        }
        if (refundedPaise > 0) {
            return "PARTIALLY_REFUNDED";
        }
        if (pendingRefundPaise > 0) {
            return "REFUND_PENDING";
        }
        return "CAPTURED";
    }
}
