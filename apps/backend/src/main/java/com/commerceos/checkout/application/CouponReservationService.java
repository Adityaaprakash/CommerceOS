package com.commerceos.checkout.application;

import com.commerceos.checkout.application.CouponEvaluationService.PureEvaluationWithPricing;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.Coupon;
import com.commerceos.checkout.domain.CouponCounter;
import com.commerceos.checkout.domain.CouponInputPolicy;
import com.commerceos.checkout.domain.CouponOperationIdentity;
import com.commerceos.checkout.domain.CouponOperationIdentity.CanonicalAddonFingerprint;
import com.commerceos.checkout.domain.CouponOperationIdentity.CanonicalLineFingerprint;
import com.commerceos.checkout.domain.CouponRedemption;
import com.commerceos.checkout.domain.CouponRedemptionState;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy.PurePromotionResult;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.CouponCounterJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponRedemptionJdbcRepository;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.CustomerCheckoutSummary;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * Authoritative PostgreSQL coupon reservation engine implementing {@link CouponReservationPort}.
 *
 * <p>Enforces global lock ordering ({@code tenants FOR SHARE -> customers FOR SHARE -> coupons FOR UPDATE
 * -> coupon_counters (GLOBAL then CUSTOMER FOR UPDATE) -> coupon_redemptions FOR UPDATE}),
 * whole-operation idempotency with request-hash conflict protection, DB {@code clock_timestamp()}
 * expiration checks, and zero oversubscription of ordinary global/personal usage caps.
 */
@Service
public class CouponReservationService implements CouponReservationPort {

    private static final int MAX_OPERATION_KEY_LEN = 128;

    private final CouponJdbcRepository couponRepository;
    private final CouponCounterJdbcRepository counterRepository;
    private final CouponRedemptionJdbcRepository redemptionRepository;
    private final CouponEvaluationService evaluationService;
    private final CustomerReadFacade customerReadFacade;
    private final TenantDirectory tenantDirectory;
    private final CheckoutCursorCodec cursorCodec;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MeterRegistry meterRegistry;
    private final AuditRecorder auditRecorder;

    public CouponReservationService(
            CouponJdbcRepository couponRepository,
            CouponCounterJdbcRepository counterRepository,
            CouponRedemptionJdbcRepository redemptionRepository,
            CouponEvaluationService evaluationService,
            CustomerReadFacade customerReadFacade,
            TenantDirectory tenantDirectory,
            CheckoutCursorCodec cursorCodec,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            ObjectProvider<AuditRecorder> auditRecorderProvider) {
        this.couponRepository = Objects.requireNonNull(couponRepository, "couponRepository must not be null");
        this.counterRepository = Objects.requireNonNull(counterRepository, "counterRepository must not be null");
        this.redemptionRepository =
                Objects.requireNonNull(redemptionRepository, "redemptionRepository must not be null");
        this.evaluationService = Objects.requireNonNull(evaluationService, "evaluationService must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        this.auditRecorder = auditRecorderProvider == null ? null : auditRecorderProvider.getIfAvailable();
    }

    @Override
    public CouponReservationResult reserve(ReserveCouponCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        PricingCommand pricingCmd = Objects.requireNonNull(command.pricingCommand(), "pricingCommand must not be null");
        if (!tenantId.equals(pricingCmd.tenantId())) {
            throw CommerceOsException.validationFailed(
                    "Pricing command tenantId must match reservation tenantId.",
                    List.of(new FieldViolation("/pricingCommand/tenantId", "Tenant mismatch.", "TENANT_MISMATCH")));
        }

        List<FieldViolation> violations = new ArrayList<>();
        String cleanOpKey = normalizeOperationKey(command.operationKey(), violations);
        String normalizedCode =
                CouponInputPolicy.normalizeRequiredCode(command.couponCode(), "/couponCode", violations);
        if (command.customerId() == null
                && (command.actorId() == null || command.actorId().isBlank())) {
            violations.add(new FieldViolation(
                    "/actorId", "Trusted caller actorId is required for guest coupon reservations.", "REQUIRED"));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid coupon reservation request.", violations);
        }

        String requestHash = buildRequestHash(tenantId, normalizedCode, command, pricingCmd);
        CouponReservationResult result = tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> reserveInTx(tenantId, cleanOpKey, normalizedCode, requestHash, command));
        recordMetric("reserve", result.idempotentReplay() ? "replay" : "created");
        return result;
    }

    @Override
    public CouponReservationResult redeem(RedeemCouponCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID reservationId = Objects.requireNonNull(command.reservationId(), "reservationId must not be null");

        CouponReservationResult result = tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> redeemInTx(tenantId, reservationId, command.orderId()));
        recordMetric("redeem", result.idempotentReplay() ? "replay" : "redeemed");
        return result;
    }

    @Override
    public CouponReservationResult redeemForLateCapture(RedeemLateCaptureCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID reservationId = Objects.requireNonNull(command.reservationId(), "reservationId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");

        CouponReservationResult result = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> redeemForLateCaptureInTx(
                        tenantId, reservationId, orderId, command.actorType(), command.actorId()));
        recordMetric("redeem_late_capture", result.idempotentReplay() ? "replay" : "redeemed");
        return result;
    }

    @Override
    public CouponReservationResult release(ReleaseCouponCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID reservationId = Objects.requireNonNull(command.reservationId(), "reservationId must not be null");
        String reason = command.reason() == null || command.reason().isBlank()
                ? "Explicit reservation release"
                : command.reason().trim();

        CouponReservationResult result = tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> releaseInTx(tenantId, reservationId, reason));
        recordMetric("release", result.idempotentReplay() ? "replay" : "released");
        return result;
    }

    @Override
    public Optional<CouponReservationResult> findById(UUID tenantId, UUID reservationId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> redemptionRepository.findById(tenantId, reservationId).map(r -> toResult(r, false, null)));
    }

    @Override
    public Optional<CouponReservationResult> findByOperationKey(UUID tenantId, String operationKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (operationKey == null || operationKey.isBlank()) {
            return Optional.empty();
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> redemptionRepository
                        .findByOperationKey(tenantId, operationKey.trim())
                        .map(r -> toResult(r, false, null)));
    }

    private CouponReservationResult reserveInTx(
            UUID tenantId, String cleanOpKey, String normalizedCode, String requestHash, ReserveCouponCommand command) {
        TenantRecord tenant = tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant workspace was not found."));
        // Serialize concurrent retries / conflicting requests on (tenantId, operationKey) before coupon locks
        // so disjoint coupons sharing an operationKey never collide into an aborted PostgreSQL TX.
        redemptionRepository.acquireOperationLock(tenantId, cleanOpKey);

        Optional<CouponRedemption> preLockReplay = redemptionRepository.findByOperationKey(tenantId, cleanOpKey);
        if (preLockReplay.isPresent()) {
            return resolveReplay(preLockReplay.get(), command.customerId(), requestHash);
        }

        if (tenant.status() != TenantStatus.ACTIVE) {
            throw CommerceOsException.forbidden("Coupon reservation is blocked when tenant status is "
                    + tenant.status().name() + ".");
        }

        // Lock customer FOR SHARE prior to coupons/counters so concurrent DPDP anonymization serializes safely.
        CustomerCheckoutSummary customerSummary = lockAndVerifyCustomerIfPresent(tenantId, command.customerId());

        Coupon coupon = couponRepository
                .lockActiveByNormalizedCode(tenantId, normalizedCode)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.COUPON_INVALID, "Coupon code is invalid or inactive."));

        Instant dbNow = counterRepository.fetchDatabaseClockTimestamp();
        PureEvaluationWithPricing evaluated = evaluationService.evaluateForLockedCoupon(
                tenantId, coupon, command.pricingCommand(), command.customerId(), customerSummary, dbNow);

        // Always track verified customer usage (never guests/unverified) so later perCustomerCap activation
        // enforces full historical usage without fabricating assignments for anonymous checkouts.
        String verifiedCustKey =
                command.customerId() != null && customerSummary != null && customerSummary.emailVerified()
                        ? CouponOperationIdentity.verifiedCustomerKey(command.customerId())
                        : null;

        counterRepository.ensureGlobalCounterExists(tenantId, coupon.id(), dbNow);
        if (verifiedCustKey != null) {
            counterRepository.ensureCustomerCounterExists(tenantId, coupon.id(), verifiedCustKey, dbNow);
        }

        CouponCounter globalCounter = counterRepository
                .lockGlobalCounter(tenantId, coupon.id())
                .orElseThrow(() -> new IllegalStateException("Global coupon counter missing after upsert"));
        CouponCounter customerCounter = verifiedCustKey == null
                ? null
                : counterRepository
                        .lockCustomerCounter(tenantId, coupon.id(), verifiedCustKey)
                        .orElseThrow(() -> new IllegalStateException("Customer coupon counter missing after upsert"));

        Optional<CouponRedemption> lockedReplay = redemptionRepository.findByOperationKey(tenantId, cleanOpKey);
        if (lockedReplay.isPresent()) {
            return resolveReplay(lockedReplay.get(), command.customerId(), requestHash);
        }

        reserveCounterCapacities(tenantId, coupon, globalCounter, customerCounter, dbNow);

        int tenantTtl = tenantDirectory.findReservationTtlMinutes(tenantId);
        int effectiveTtl = resolveEffectiveTtlMinutes(tenantTtl, command.ttlMinutesOverride());
        Instant expiresAt = dbNow.plus(Duration.ofMinutes(effectiveTtl));
        PurePromotionResult promo = evaluated.promoResult();

        CouponRedemption created = new CouponRedemption(
                UUID.randomUUID(),
                tenantId,
                coupon.id(),
                command.customerId(),
                verifiedCustKey,
                command.orderId(),
                cleanOpKey,
                requestHash,
                coupon.normalizedCode(),
                coupon.version(),
                coupon.discountType(),
                promo.eligibleBasisPaise(),
                promo.discountAmountPaise(),
                Money.INR,
                CouponRedemptionState.RESERVED,
                false,
                null,
                null,
                dbNow,
                expiresAt,
                null,
                null,
                null,
                1L,
                dbNow,
                dbNow);
        try {
            redemptionRepository.insert(created);
        } catch (DataIntegrityViolationException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Coupon reservation conflicts with an existing active order or operation.");
        }
        return toResult(created, false, evaluated.pricingResult());
    }

    private void reserveCounterCapacities(
            UUID tenantId, Coupon coupon, CouponCounter globalCounter, CouponCounter customerCounter, Instant dbNow) {
        if (counterRepository.incrementReserved(tenantId, globalCounter.id(), coupon.usageCap(), dbNow) != 1) {
            recordMetric("cap_exhausted", "global");
            throw CommerceOsException.of(ApiErrorCode.COUPON_CAP_REACHED, "Coupon global usage limit reached.");
        }
        if (customerCounter != null
                && counterRepository.incrementReserved(tenantId, customerCounter.id(), coupon.perCustomerCap(), dbNow)
                        != 1) {
            recordMetric("cap_exhausted", "customer");
            throw CommerceOsException.of(ApiErrorCode.COUPON_CAP_REACHED, "Coupon per-customer usage limit reached.");
        }
    }

    private CouponReservationResult redeemInTx(UUID tenantId, UUID reservationId, UUID orderId) {
        CouponRedemption snapshot = redemptionRepository
                .findById(tenantId, reservationId)
                .orElseThrow(() -> CommerceOsException.notFound("Coupon reservation was not found."));

        // Global lock order: coupons -> counters (GLOBAL, CUSTOMER) -> redemptions.
        couponRepository.lockById(tenantId, snapshot.couponId());
        CouponCounter globalCounter = counterRepository
                .lockGlobalCounter(tenantId, snapshot.couponId())
                .orElseThrow(() -> new IllegalStateException("Global coupon counter missing"));
        Optional<CouponCounter> custCounterOpt = snapshot.verifiedCustomerKey() == null
                ? Optional.empty()
                : counterRepository.lockCustomerCounter(tenantId, snapshot.couponId(), snapshot.verifiedCustomerKey());

        CouponRedemption locked = redemptionRepository
                .lockById(tenantId, reservationId)
                .orElseThrow(() -> CommerceOsException.notFound("Coupon reservation was not found."));
        if (orderId != null && locked.orderId() != null && !orderId.equals(locked.orderId())) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Coupon reservation belongs to a different order.");
        }
        if (locked.state() == CouponRedemptionState.REDEEMED) {
            return toResult(locked, true, null);
        }
        if (locked.state() != CouponRedemptionState.RESERVED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Coupon reservation cannot be redeemed from state "
                            + locked.state().name() + ".");
        }
        CouponCounter custCounter = resolveLockedCustomerCounter(tenantId, locked, custCounterOpt);

        Instant dbNow = counterRepository.fetchDatabaseClockTimestamp();
        int transitioned =
                redemptionRepository.transitionReservedToRedeemed(tenantId, reservationId, orderId, dbNow, dbNow);
        if (transitioned != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Coupon reservation has expired and cannot be redeemed.");
        }
        if (counterRepository.transitionReservedToRedeemed(tenantId, globalCounter.id(), dbNow) != 1) {
            throw new IllegalStateException("Failed to transition global coupon counter to redeemed");
        }
        if (custCounter != null
                && counterRepository.transitionReservedToRedeemed(tenantId, custCounter.id(), dbNow) != 1) {
            throw new IllegalStateException("Failed to transition customer coupon counter to redeemed");
        }

        CouponRedemption updated =
                redemptionRepository.findById(tenantId, reservationId).orElseThrow();
        return toResult(updated, false, null);
    }

    private CouponReservationResult redeemForLateCaptureInTx(
            UUID tenantId, UUID reservationId, UUID orderId, ActorType actorType, String actorId) {
        CouponRedemption snapshot = redemptionRepository
                .findById(tenantId, reservationId)
                .orElseThrow(() -> CommerceOsException.notFound("Coupon reservation was not found."));

        // Global lock order: coupons -> counters (GLOBAL, CUSTOMER) -> redemptions.
        Coupon coupon = couponRepository
                .lockById(tenantId, snapshot.couponId())
                .orElseThrow(() -> new IllegalStateException("Coupon definition missing"));
        CouponCounter globalCounter = counterRepository
                .lockGlobalCounter(tenantId, snapshot.couponId())
                .orElseThrow(() -> new IllegalStateException("Global coupon counter missing"));
        Optional<CouponCounter> custCounterOpt = snapshot.verifiedCustomerKey() == null
                ? Optional.empty()
                : counterRepository.lockCustomerCounter(tenantId, snapshot.couponId(), snapshot.verifiedCustomerKey());

        CouponRedemption locked = redemptionRepository
                .lockById(tenantId, reservationId)
                .orElseThrow(() -> CommerceOsException.notFound("Coupon reservation was not found."));
        if (locked.orderId() != null && !orderId.equals(locked.orderId())) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Coupon reservation belongs to a different order.");
        }
        if (locked.state() == CouponRedemptionState.REDEEMED) {
            return toResult(locked, true, null);
        }
        CouponCounter custCounter = resolveLockedCustomerCounter(tenantId, locked, custCounterOpt);
        Instant dbNow = counterRepository.fetchDatabaseClockTimestamp();

        if (locked.state() == CouponRedemptionState.RESERVED) {
            return redeemReservedIgnoringExpiryInTx(
                    tenantId, reservationId, orderId, globalCounter, custCounter, dbNow);
        }
        if (locked.state() != CouponRedemptionState.EXPIRED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Coupon reservation cannot be redeemed for late capture from state "
                            + locked.state().name() + ".");
        }
        return redeemExpiredLateCaptureInTx(
                tenantId, coupon, reservationId, orderId, globalCounter, custCounter, actorType, actorId, dbNow);
    }

    private CouponReservationResult redeemReservedIgnoringExpiryInTx(
            UUID tenantId,
            UUID reservationId,
            UUID orderId,
            CouponCounter globalCounter,
            CouponCounter custCounter,
            Instant dbNow) {
        if (redemptionRepository.transitionReservedToRedeemedIgnoringExpiry(
                        tenantId, reservationId, orderId, dbNow, dbNow)
                != 1) {
            throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Coupon reservation could not be redeemed.");
        }
        if (counterRepository.transitionReservedToRedeemed(tenantId, globalCounter.id(), dbNow) != 1) {
            throw new IllegalStateException("Failed to transition global coupon counter to redeemed");
        }
        if (custCounter != null
                && counterRepository.transitionReservedToRedeemed(tenantId, custCounter.id(), dbNow) != 1) {
            throw new IllegalStateException("Failed to transition customer coupon counter to redeemed");
        }
        return toResult(redemptionRepository.findById(tenantId, reservationId).orElseThrow(), false, null);
    }

    private CouponReservationResult redeemExpiredLateCaptureInTx(
            UUID tenantId,
            Coupon coupon,
            UUID reservationId,
            UUID orderId,
            CouponCounter globalCounter,
            CouponCounter custCounter,
            ActorType actorType,
            String actorId,
            Instant dbNow) {
        boolean globalOverage = applyLateCaptureCounterIncrement(tenantId, globalCounter, coupon.usageCap(), dbNow);
        boolean customerOverage = custCounter != null
                && applyLateCaptureCounterIncrement(tenantId, custCounter, coupon.perCustomerCap(), dbNow);
        boolean anyOverage = globalOverage || customerOverage;

        if (redemptionRepository.transitionExpiredToRedeemed(tenantId, reservationId, orderId, anyOverage, dbNow, dbNow)
                != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Expired coupon reservation could not be redeemed.");
        }
        recordLateCaptureOverageAuditIfNeeded(
                tenantId,
                coupon,
                reservationId,
                orderId,
                anyOverage,
                globalOverage,
                customerOverage,
                actorType,
                actorId,
                dbNow);
        return toResult(redemptionRepository.findById(tenantId, reservationId).orElseThrow(), false, null);
    }

    private void recordLateCaptureOverageAuditIfNeeded(
            UUID tenantId,
            Coupon coupon,
            UUID reservationId,
            UUID orderId,
            boolean anyOverage,
            boolean globalOverage,
            boolean customerOverage,
            ActorType actorType,
            String actorId,
            Instant dbNow) {
        if (!anyOverage || auditRecorder == null) {
            return;
        }
        ActorType effectiveActor = actorType == null || actorType == ActorType.ANONYMOUS ? ActorType.SYSTEM : actorType;
        String cleanActor = actorId == null || actorId.isBlank() ? "system:payment-capture" : actorId.trim();
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                cleanActor,
                effectiveActor,
                null,
                "COUPON_LATE_CAPTURE_OVERAGE",
                "coupon_redemption:" + reservationId,
                AuditResult.SUCCESS,
                java.util.Map.of(
                        "couponId", coupon.id().toString(),
                        "couponCode", coupon.normalizedCode(),
                        "redemptionId", reservationId.toString(),
                        "orderId", orderId.toString(),
                        "globalOverage", globalOverage,
                        "customerOverage", customerOverage),
                dbNow,
                orderId.toString()));
    }

    private boolean applyLateCaptureCounterIncrement(UUID tenantId, CouponCounter counter, Integer cap, Instant dbNow) {
        if (counter.hasOrdinaryCapacityForNext(cap)
                && counterRepository.incrementRedeemedDirect(tenantId, counter.id(), cap, dbNow) == 1) {
            return false;
        }
        if (counterRepository.incrementOverageRedeemedCount(tenantId, counter.id(), dbNow) != 1) {
            throw new IllegalStateException("Failed to increment coupon overage counter " + counter.id());
        }
        return true;
    }

    private CouponReservationResult releaseInTx(UUID tenantId, UUID reservationId, String reason) {
        CouponRedemption snapshot = redemptionRepository
                .findById(tenantId, reservationId)
                .orElseThrow(() -> CommerceOsException.notFound("Coupon reservation was not found."));

        couponRepository.lockById(tenantId, snapshot.couponId());
        CouponCounter globalCounter = counterRepository
                .lockGlobalCounter(tenantId, snapshot.couponId())
                .orElseThrow(() -> new IllegalStateException("Global coupon counter missing"));
        Optional<CouponCounter> custCounterOpt = snapshot.verifiedCustomerKey() == null
                ? Optional.empty()
                : counterRepository.lockCustomerCounter(tenantId, snapshot.couponId(), snapshot.verifiedCustomerKey());

        CouponRedemption locked = redemptionRepository
                .lockById(tenantId, reservationId)
                .orElseThrow(() -> CommerceOsException.notFound("Coupon reservation was not found."));
        if (locked.state() == CouponRedemptionState.RELEASED) {
            return toResult(locked, true, null);
        }
        if (locked.state() != CouponRedemptionState.RESERVED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Only RESERVED coupon holds may be released (current state: "
                            + locked.state().name()
                            + ").");
        }
        CouponCounter custCounter = resolveLockedCustomerCounter(tenantId, locked, custCounterOpt);

        Instant dbNow = counterRepository.fetchDatabaseClockTimestamp();
        if (redemptionRepository.transitionReservedToReleased(tenantId, reservationId, reason, dbNow, dbNow) != 1) {
            throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Coupon reservation could not be released.");
        }
        if (counterRepository.decrementReserved(tenantId, globalCounter.id(), dbNow) != 1) {
            throw new IllegalStateException("Failed to decrement global reserved coupon counter");
        }
        if (custCounter != null && counterRepository.decrementReserved(tenantId, custCounter.id(), dbNow) != 1) {
            throw new IllegalStateException("Failed to decrement customer reserved coupon counter");
        }

        CouponRedemption updated =
                redemptionRepository.findById(tenantId, reservationId).orElseThrow();
        return toResult(updated, false, null);
    }

    private CouponCounter resolveLockedCustomerCounter(
            UUID tenantId, CouponRedemption locked, Optional<CouponCounter> preLocked) {
        if (locked.verifiedCustomerKey() == null) {
            return null;
        }
        return preLocked
                .or(() -> counterRepository.lockCustomerCounter(
                        tenantId, locked.couponId(), locked.verifiedCustomerKey()))
                .orElseThrow(() -> new IllegalStateException("Customer coupon counter missing"));
    }

    private CustomerCheckoutSummary lockAndVerifyCustomerIfPresent(UUID tenantId, UUID customerId) {
        if (customerId == null) {
            return null;
        }
        CustomerCheckoutSummary summary = customerReadFacade
                .findCustomerLockedForShare(tenantId, customerId)
                .orElseThrow(() -> CommerceOsException.notFound("Customer record was not found."));
        if (!summary.active()) {
            throw CommerceOsException.of(ApiErrorCode.COUPON_INVALID, "Customer profile is disabled or anonymized.");
        }
        return summary;
    }

    private static CouponReservationResult resolveReplay(
            CouponRedemption existing, UUID callerCustomerId, String expectedRequestHash) {
        if (!Objects.equals(existing.customerId(), callerCustomerId)) {
            throw CommerceOsException.notFound("Coupon reservation was not found.");
        }
        if (!existing.requestHash().equals(expectedRequestHash)) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Operation key was already used with a different coupon reservation payload.");
        }
        return toResult(existing, true, null);
    }

    private static int resolveEffectiveTtlMinutes(int tenantTtl, Integer override) {
        int raw = override != null ? override : tenantTtl;
        if (raw < 5 || raw > 30) {
            throw CommerceOsException.validationFailed(
                    "Coupon hold TTL must be between 5 and 30 minutes.",
                    List.of(new FieldViolation(
                            "/ttlMinutesOverride",
                            "Coupon hold TTL must be between 5 and 30 minutes.",
                            "INVALID_RESERVATION_TTL")));
        }
        return raw;
    }

    private static String normalizeOperationKey(String rawKey, List<FieldViolation> violations) {
        if (rawKey == null || rawKey.isBlank()) {
            violations.add(new FieldViolation("/operationKey", "operationKey is required.", "REQUIRED"));
            return null;
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > MAX_OPERATION_KEY_LEN) {
            violations.add(new FieldViolation(
                    "/operationKey",
                    "operationKey must not exceed " + MAX_OPERATION_KEY_LEN + " characters.",
                    "TOO_LONG"));
            return null;
        }
        return trimmed;
    }

    private String buildRequestHash(
            UUID tenantId, String normalizedCode, ReserveCouponCommand command, PricingCommand pricingCmd) {
        List<CanonicalLineFingerprint> lineFingerprints =
                new ArrayList<>(pricingCmd.lines().size());
        for (PricingLineCommand l : pricingCmd.lines()) {
            List<CanonicalAddonFingerprint> addonFingerprints = l.addonSelections().stream()
                    .map(a -> new CanonicalAddonFingerprint(a.addonId(), a.inputValue()))
                    .toList();
            lineFingerprints.add(new CanonicalLineFingerprint(
                    l.lineId(),
                    l.productId(),
                    l.variantId(),
                    l.quantity(),
                    l.lineDiscount() != null ? l.lineDiscount().amountMinor() : 0L,
                    addonFingerprints));
        }
        String ownerScope = command.customerId() == null
                ? (command.actorType() == null ? "ANON" : command.actorType().name())
                        + ":"
                        + command.actorId().trim()
                : null;
        return cursorCodec.hmacHex(CouponOperationIdentity.canonicalReservationPayload(
                tenantId,
                normalizedCode,
                command.customerId(),
                ownerScope,
                command.orderId(),
                pricingCmd.mode().name(),
                pricingCmd.destinationAddressId(),
                pricingCmd.destinationStateCode(),
                lineFingerprints));
    }

    private static CouponReservationResult toResult(
            CouponRedemption r,
            boolean replay,
            com.commerceos.checkout.domain.PricingDomainModels.PricingResult pricing) {
        return new CouponReservationResult(
                r.id(),
                r.tenantId(),
                r.couponId(),
                r.couponCodeSnapshot(),
                r.couponVersionSnapshot(),
                r.discountTypeSnapshot(),
                r.customerId(),
                r.orderId(),
                r.operationKey(),
                Money.inr(r.eligibleBasisPaise()),
                Money.inr(r.discountAmountPaise()),
                r.state(),
                r.overageFlag(),
                r.reservedAt(),
                r.expiresAt(),
                r.redeemedAt(),
                r.releasedAt(),
                r.expiredAt(),
                r.releaseReason(),
                replay,
                pricing);
    }

    private void recordMetric(String action, String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.checkout.coupon.reservations", "action", action, "outcome", outcome)
                    .increment();
        }
    }
}
