package com.commerceos.orders.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Commercial order aggregate root enforcing Phase 6A monetary reconciliation, tenant ownership
 * constraints, optimistic versioning, and explicit domain state transitions.
 */
public record Order(
        UUID id,
        UUID tenantId,
        OrderNumber displayNumber,
        UUID customerId,
        UUID quoteId,
        UUID cartId,
        UUID couponId,
        UUID stockReservationGroupId,
        UUID couponRedemptionId,
        UUID parentOrderId,
        UUID exchangeId,
        OrderPaymentMethod paymentMethod,
        boolean testOrder,
        String guestAccessHash,
        Instant guestAccessExpiresAt,
        boolean historicalCustomerExcluded,
        String contactSnapshotJson,
        String addressSnapshotJson,
        String policySnapshotJson,
        String currency,
        long subtotalPaise,
        long discountPaise,
        long shippingPaise,
        long shippingDiscountPaise,
        long codFeePaise,
        long taxablePaise,
        long cgstPaise,
        long sgstPaise,
        long utgstPaise,
        long igstPaise,
        long taxPaise,
        long grandTotalPaise,
        OrderStatus status,
        boolean exceptionFlag,
        Instant anonymizedAt,
        Instant reservationExpiresAt,
        Instant confirmedAt,
        Instant expiredAt,
        Instant cancelledAt,
        Instant completedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");

    public Order {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(displayNumber, "displayNumber must not be null");
        Objects.requireNonNull(paymentMethod, "paymentMethod must not be null");
        validateOwnership(customerId, guestAccessHash, guestAccessExpiresAt);
        validateSnapshots(contactSnapshotJson, addressSnapshotJson, policySnapshotJson);
        validateMonetaryAmounts(
                currency,
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                codFeePaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise);
        validateLifecycle(status, version, createdAt, updatedAt);
    }

    private static void validateOwnership(UUID customerId, String guestAccessHash, Instant guestAccessExpiresAt) {
        if (guestAccessHash != null && !HEX64.matcher(guestAccessHash).matches()) {
            throw new IllegalArgumentException("guestAccessHash must be 64-character lowercase hex");
        }
        if ((guestAccessHash == null) != (guestAccessExpiresAt == null)) {
            throw new IllegalArgumentException("guestAccessHash and guestAccessExpiresAt must be set together");
        }
        if (customerId != null && guestAccessHash != null) {
            throw new IllegalArgumentException("customerId and guestAccessHash cannot both be populated");
        }
    }

    private static void validateSnapshots(String contactJson, String addressJson, String policyJson) {
        requireNonBlank(contactJson, "contactSnapshotJson");
        requireNonBlank(addressJson, "addressSnapshotJson");
        requireNonBlank(policyJson, "policySnapshotJson");
    }

    private static void validateMonetaryAmounts(
            String currency,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise) {
        OrderMoneyPolicy.requireInrCurrency(currency);
        OrderMoneyPolicy.requireSafeNonNegative(subtotalPaise, "subtotalPaise");
        OrderMoneyPolicy.requireSafeNonNegative(discountPaise, "discountPaise");
        OrderMoneyPolicy.requireSafeNonNegative(shippingPaise, "shippingPaise");
        OrderMoneyPolicy.requireSafeNonNegative(shippingDiscountPaise, "shippingDiscountPaise");
        OrderMoneyPolicy.requireSafeNonNegative(codFeePaise, "codFeePaise");
        OrderMoneyPolicy.requireSafeNonNegative(taxablePaise, "taxablePaise");
        OrderMoneyPolicy.requireSafeNonNegative(cgstPaise, "cgstPaise");
        OrderMoneyPolicy.requireSafeNonNegative(sgstPaise, "sgstPaise");
        OrderMoneyPolicy.requireSafeNonNegative(utgstPaise, "utgstPaise");
        OrderMoneyPolicy.requireSafeNonNegative(igstPaise, "igstPaise");
        OrderMoneyPolicy.requireSafeNonNegative(taxPaise, "taxPaise");
        OrderMoneyPolicy.requireSafeNonNegative(grandTotalPaise, "grandTotalPaise");
        long gstSum = OrderMoneyPolicy.checkedAdd(
                OrderMoneyPolicy.checkedAdd(cgstPaise, sgstPaise, "cgst+sgst"),
                OrderMoneyPolicy.checkedAdd(utgstPaise, igstPaise, "utgst+igst"),
                "taxPaise");
        if (gstSum != taxPaise) {
            throw new IllegalArgumentException("GST components do not reconcile with taxPaise");
        }
        if (OrderMoneyPolicy.checkedAdd(taxablePaise, taxPaise, "grandTotalPaise") != grandTotalPaise) {
            throw new IllegalArgumentException("taxablePaise + taxPaise does not reconcile with grandTotalPaise");
        }
    }

    private static void validateLifecycle(OrderStatus status, long version, Instant createdAt, Instant updatedAt) {
        Objects.requireNonNull(status, "status must not be null");
        if (version < 1L) {
            throw new IllegalArgumentException("version must be >= 1");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        if (updatedAt.isBefore(createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt");
        }
    }

    private static void requireNonBlank(String val, String field) {
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }

    public static Order createPendingPrepaid(
            UUID id,
            UUID tenantId,
            OrderNumber displayNumber,
            UUID customerId,
            UUID quoteId,
            UUID cartId,
            UUID couponId,
            boolean testOrder,
            String guestAccessHash,
            Instant guestAccessExpiresAt,
            String contactSnapshotJson,
            String addressSnapshotJson,
            String policySnapshotJson,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise,
            Instant createdAt) {
        if (customerId == null && guestAccessHash == null) {
            throw new IllegalArgumentException("Prepaid order requires either customerId or guestAccessHash");
        }
        return new Order(
                id,
                tenantId,
                displayNumber,
                customerId,
                quoteId,
                cartId,
                couponId,
                null,
                null,
                null,
                null,
                OrderPaymentMethod.PREPAID,
                testOrder,
                guestAccessHash,
                guestAccessExpiresAt,
                false,
                contactSnapshotJson,
                addressSnapshotJson,
                policySnapshotJson,
                "INR",
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                0L,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise,
                OrderStatus.PENDING_PAYMENT,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                1L,
                createdAt,
                createdAt);
    }

    public static Order createReplacementOrder(
            UUID id,
            UUID tenantId,
            OrderNumber displayNumber,
            Order originalOrder,
            UUID exchangeId,
            UUID stockReservationGroupId,
            Instant reservationExpiresAt,
            Instant createdAt) {
        Objects.requireNonNull(originalOrder, "originalOrder must not be null");
        Objects.requireNonNull(exchangeId, "exchangeId must not be null");
        Objects.requireNonNull(stockReservationGroupId, "stockReservationGroupId must not be null");
        Objects.requireNonNull(reservationExpiresAt, "reservationExpiresAt must not be null");
        if (originalOrder.customerId() == null && originalOrder.guestAccessHash() == null) {
            throw new IllegalArgumentException(
                    "Replacement order requires either customerId or guestAccessHash from original order");
        }
        return new Order(
                id,
                tenantId,
                displayNumber,
                originalOrder.customerId(),
                null,
                null,
                null,
                stockReservationGroupId,
                null,
                originalOrder.id(),
                exchangeId,
                OrderPaymentMethod.PREPAID,
                originalOrder.testOrder(),
                originalOrder.guestAccessHash(),
                originalOrder.guestAccessExpiresAt(),
                originalOrder.historicalCustomerExcluded(),
                originalOrder.contactSnapshotJson(),
                originalOrder.addressSnapshotJson(),
                originalOrder.policySnapshotJson(),
                originalOrder.currency(),
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                OrderStatus.CONFIRMED,
                false,
                originalOrder.anonymizedAt(),
                reservationExpiresAt,
                createdAt,
                null,
                null,
                null,
                1L,
                createdAt,
                createdAt);
    }

    public static Order createPendingCod(
            UUID id,
            UUID tenantId,
            OrderNumber displayNumber,
            UUID customerId,
            UUID quoteId,
            UUID cartId,
            UUID couponId,
            boolean testOrder,
            String guestAccessHash,
            Instant guestAccessExpiresAt,
            String contactSnapshotJson,
            String addressSnapshotJson,
            String policySnapshotJson,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise,
            Instant createdAt) {
        if (customerId == null && guestAccessHash == null) {
            throw new IllegalArgumentException("COD order requires either customerId or guestAccessHash");
        }
        return new Order(
                id,
                tenantId,
                displayNumber,
                customerId,
                quoteId,
                cartId,
                couponId,
                null,
                null,
                null,
                null,
                OrderPaymentMethod.COD,
                testOrder,
                guestAccessHash,
                guestAccessExpiresAt,
                false,
                contactSnapshotJson,
                addressSnapshotJson,
                policySnapshotJson,
                "INR",
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                codFeePaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise,
                OrderStatus.PENDING_PAYMENT,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                1L,
                createdAt,
                createdAt);
    }

    public Order attachReservations(
            UUID stockResGroupId, Instant reservationExpiresAt, UUID couponRedemptionId, Instant now) {
        Objects.requireNonNull(stockResGroupId, "stockResGroupId must not be null");
        Objects.requireNonNull(reservationExpiresAt, "reservationExpiresAt must not be null");
        return new Order(
                id,
                tenantId,
                displayNumber,
                customerId,
                quoteId,
                cartId,
                couponId,
                stockResGroupId,
                couponRedemptionId,
                parentOrderId,
                exchangeId,
                paymentMethod,
                testOrder,
                guestAccessHash,
                guestAccessExpiresAt,
                historicalCustomerExcluded,
                contactSnapshotJson,
                addressSnapshotJson,
                policySnapshotJson,
                currency,
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                codFeePaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise,
                status,
                exceptionFlag,
                anonymizedAt,
                reservationExpiresAt,
                confirmedAt,
                expiredAt,
                cancelledAt,
                completedAt,
                version,
                createdAt,
                now);
    }

    public OrderOwnershipType ownershipType() {
        if (anonymizedAt != null || (customerId == null && guestAccessHash == null)) {
            return OrderOwnershipType.ANONYMIZED;
        }
        return customerId != null ? OrderOwnershipType.ACCOUNT : OrderOwnershipType.GUEST;
    }

    public Order confirmPrepaid(Instant occurredAt) {
        if (paymentMethod != OrderPaymentMethod.PREPAID) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Only PREPAID orders support confirmPrepaid.");
        }
        return transitionTo(OrderStatus.CONFIRMED, occurredAt);
    }

    public Order confirmCod(Instant occurredAt) {
        if (paymentMethod != OrderPaymentMethod.COD) {
            throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Only COD orders support confirmCod.");
        }
        return transitionTo(OrderStatus.CONFIRMED, occurredAt);
    }

    public Order markReservationExpired(Instant occurredAt) {
        if (paymentMethod != OrderPaymentMethod.PREPAID) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Only PREPAID orders expire due to reservation timeout.");
        }
        return transitionTo(OrderStatus.EXPIRED, occurredAt);
    }

    /** Restores an expired prepaid order on verified late payment capture (BR-INV-05 / ADR-011). */
    public Order recoverLateCapture(Instant occurredAt) {
        if (paymentMethod != OrderPaymentMethod.PREPAID || status != OrderStatus.EXPIRED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Late-capture recovery requires an EXPIRED PREPAID order.");
        }
        return transitionTo(OrderStatus.CONFIRMED, occurredAt);
    }

    public Order startProcessing(Instant occurredAt) {
        return transitionTo(OrderStatus.PROCESSING, occurredAt);
    }

    public Order complete(Instant occurredAt) {
        return transitionTo(OrderStatus.COMPLETED, occurredAt);
    }

    public Order cancel(Instant occurredAt) {
        return transitionTo(OrderStatus.CANCELLED, occurredAt);
    }

    public Order markRtoReturned(Instant occurredAt) {
        return transitionTo(OrderStatus.RTO_RETURNED, occurredAt);
    }

    public Order markException(boolean flag, Instant occurredAt) {
        return new Order(
                id,
                tenantId,
                displayNumber,
                customerId,
                quoteId,
                cartId,
                couponId,
                stockReservationGroupId,
                couponRedemptionId,
                parentOrderId,
                exchangeId,
                paymentMethod,
                testOrder,
                guestAccessHash,
                guestAccessExpiresAt,
                historicalCustomerExcluded,
                contactSnapshotJson,
                addressSnapshotJson,
                policySnapshotJson,
                currency,
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                codFeePaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise,
                status,
                flag,
                anonymizedAt,
                reservationExpiresAt,
                confirmedAt,
                expiredAt,
                cancelledAt,
                completedAt,
                version + 1L,
                createdAt,
                occurredAt);
    }

    public Order linkVerifiedCustomer(UUID verifiedCustomerId, Instant occurredAt) {
        Objects.requireNonNull(verifiedCustomerId, "verifiedCustomerId must not be null");
        if (historicalCustomerExcluded) {
            throw CommerceOsException.conflict("Anonymized historical order cannot be linked to a customer account.");
        }
        if (customerId != null) {
            if (customerId.equals(verifiedCustomerId)) {
                return this;
            }
            throw CommerceOsException.conflict("Order is already linked to another customer.");
        }
        return new Order(
                id,
                tenantId,
                displayNumber,
                verifiedCustomerId,
                quoteId,
                cartId,
                couponId,
                stockReservationGroupId,
                couponRedemptionId,
                parentOrderId,
                exchangeId,
                paymentMethod,
                testOrder,
                null,
                null,
                false,
                contactSnapshotJson,
                addressSnapshotJson,
                policySnapshotJson,
                currency,
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                codFeePaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise,
                status,
                exceptionFlag,
                anonymizedAt,
                reservationExpiresAt,
                confirmedAt,
                expiredAt,
                cancelledAt,
                completedAt,
                version + 1L,
                createdAt,
                occurredAt);
    }

    public Order anonymizePii(String erasedContactJson, String erasedAddressJson, Instant occurredAt) {
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
        return new Order(
                id,
                tenantId,
                displayNumber,
                null,
                quoteId,
                cartId,
                couponId,
                stockReservationGroupId,
                couponRedemptionId,
                parentOrderId,
                exchangeId,
                paymentMethod,
                testOrder,
                null,
                null,
                true,
                erasedContactJson,
                erasedAddressJson,
                policySnapshotJson,
                currency,
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                codFeePaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise,
                status,
                exceptionFlag,
                anonymizedAt == null ? occurredAt : anonymizedAt,
                reservationExpiresAt,
                confirmedAt,
                expiredAt,
                cancelledAt,
                completedAt,
                version + 1L,
                createdAt,
                occurredAt);
    }

    private Order transitionTo(OrderStatus target, Instant occurredAt) {
        Objects.requireNonNull(target, "target status must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
        if (!status.canTransitionTo(target)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Order transition from " + status.name() + " to " + target.name() + " is not permitted.");
        }
        Instant nextConfirmedAt = target == OrderStatus.CONFIRMED ? occurredAt : confirmedAt;
        Instant nextExpiredAt = target == OrderStatus.EXPIRED ? occurredAt : expiredAt;
        Instant nextCancelledAt = target == OrderStatus.CANCELLED ? occurredAt : cancelledAt;
        Instant nextCompletedAt = target == OrderStatus.COMPLETED ? occurredAt : completedAt;
        return new Order(
                id,
                tenantId,
                displayNumber,
                customerId,
                quoteId,
                cartId,
                couponId,
                stockReservationGroupId,
                couponRedemptionId,
                parentOrderId,
                exchangeId,
                paymentMethod,
                testOrder,
                guestAccessHash,
                guestAccessExpiresAt,
                historicalCustomerExcluded,
                contactSnapshotJson,
                addressSnapshotJson,
                policySnapshotJson,
                currency,
                subtotalPaise,
                discountPaise,
                shippingPaise,
                shippingDiscountPaise,
                codFeePaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                taxPaise,
                grandTotalPaise,
                target,
                exceptionFlag,
                anonymizedAt,
                reservationExpiresAt,
                nextConfirmedAt,
                nextExpiredAt,
                nextCancelledAt,
                nextCompletedAt,
                version + 1L,
                createdAt,
                occurredAt);
    }
}
