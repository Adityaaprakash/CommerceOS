package com.commerceos.checkout.internal.privacy;

import com.commerceos.checkout.domain.CouponOperationIdentity;
import com.commerceos.checkout.domain.CouponRedemption;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.CouponCounterJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponRedemptionJdbcRepository;
import com.commerceos.customers.application.CustomerPrivacyParticipant;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Coordinates DPDP personal-data export and customer anonymization across coupon redemptions and
 * customer-scoped counters without releasing redeemed historical accounting or retaining raw customer
 * identifiers.
 */
@Component
@Order(30)
public class CouponCustomerPrivacyParticipant implements CustomerPrivacyParticipant {

    private static final String PARTICIPANT_NAME = "checkout_coupons";
    private static final String EXPORT_MODULE = "coupon_redemptions";
    private static final String ANON_REASON = "DPDP_CUSTOMER_ANONYMIZED";

    private final CouponJdbcRepository couponRepository;
    private final CouponCounterJdbcRepository counterRepository;
    private final CouponRedemptionJdbcRepository redemptionRepository;
    private final CheckoutCursorCodec cursorCodec;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CouponCustomerPrivacyParticipant(
            CouponJdbcRepository couponRepository,
            CouponCounterJdbcRepository counterRepository,
            CouponRedemptionJdbcRepository redemptionRepository,
            CheckoutCursorCodec cursorCodec,
            TenantTransactionExecutor tenantTxExecutor) {
        this.couponRepository = Objects.requireNonNull(couponRepository, "couponRepository must not be null");
        this.counterRepository = Objects.requireNonNull(counterRepository, "counterRepository must not be null");
        this.redemptionRepository =
                Objects.requireNonNull(redemptionRepository, "redemptionRepository must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    @Override
    public String participantName() {
        return PARTICIPANT_NAME;
    }

    @Override
    public PropagationOutcome onCustomerAnonymized(
            UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        String originalKey = CouponOperationIdentity.verifiedCustomerKey(customerId);
        String erasedKey = "erased:" + cursorCodec.hmacHex("coupon-anon|" + tenantId + "|" + customerId);
        String erasedReqSeed = cursorCodec.hmacHex("coupon-req-erase|" + tenantId + "|" + customerId);

        List<UUID> couponIds = redemptionRepository.findDistinctCouponIdsForCustomer(tenantId, customerId);
        int releasedReserved = 0;
        for (UUID couponId : couponIds) {
            // Strict global lock order: customers (already held FOR UPDATE) -> coupons -> counters -> redemptions.
            couponRepository.lockById(tenantId, couponId);
            var globalCounter = counterRepository.lockGlobalCounter(tenantId, couponId);
            var custCounter = counterRepository.lockCustomerCounter(tenantId, couponId, originalKey);
            List<CouponRedemption> openReserved =
                    redemptionRepository.lockActiveByCouponAndCustomer(tenantId, couponId, customerId);
            for (CouponRedemption reservation : openReserved) {
                int transitioned = redemptionRepository.transitionReservedToReleased(
                        tenantId, reservation.id(), ANON_REASON, occurredAt, occurredAt);
                if (transitioned == 1) {
                    globalCounter.ifPresent(g -> counterRepository.decrementReserved(tenantId, g.id(), occurredAt));
                    custCounter.ifPresent(c -> counterRepository.decrementReserved(tenantId, c.id(), occurredAt));
                    releasedReserved++;
                }
            }
        }

        int scrubbedRedemptions = redemptionRepository.anonymizeCustomerRedemptions(
                tenantId, customerId, erasedKey, erasedReqSeed, occurredAt);
        int scrubbedCounters = counterRepository.anonymizeCustomerKey(tenantId, originalKey, erasedKey, occurredAt);

        return new PropagationOutcome(
                PARTICIPANT_NAME,
                PropagationStatus.COMPLETED,
                "releasedReserved="
                        + releasedReserved
                        + ",scrubbedRedemptions="
                        + scrubbedRedemptions
                        + ",scrubbedCounters="
                        + scrubbedCounters);
    }

    @Override
    public Optional<PrivacyParticipantExportSection> exportCustomerData(UUID tenantId, UUID customerId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        List<CouponRedemption> ownRedemptions = redemptionRepository.listByCustomerId(tenantId, customerId);
        if (ownRedemptions.isEmpty()) {
            return Optional.of(new PrivacyParticipantExportSection(EXPORT_MODULE, List.of()));
        }
        List<Map<String, Object>> rows = ownRedemptions.stream()
                .map(CouponCustomerPrivacyParticipant::toExportRow)
                .toList();
        return Optional.of(new PrivacyParticipantExportSection(EXPORT_MODULE, rows));
    }

    private static Map<String, Object> toExportRow(CouponRedemption r) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("redemptionId", r.id().toString());
        row.put("couponId", r.couponId().toString());
        row.put("couponCode", r.couponCodeSnapshot());
        row.put("state", r.state().name());
        row.put("discountType", r.discountTypeSnapshot().name());
        row.put("discountAmountPaise", r.discountAmountPaise());
        row.put("currency", r.currency());
        row.put("reservedAt", r.reservedAt().toString());
        row.put("expiresAt", r.expiresAt().toString());
        if (r.redeemedAt() != null) {
            row.put("redeemedAt", r.redeemedAt().toString());
        }
        if (r.releasedAt() != null) {
            row.put("releasedAt", r.releasedAt().toString());
        }
        if (r.expiredAt() != null) {
            row.put("expiredAt", r.expiredAt().toString());
        }
        return row;
    }
}
