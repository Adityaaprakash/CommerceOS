package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.checkout.application.CouponDtos.CouponPageResponse;
import com.commerceos.checkout.application.CouponDtos.CouponResponse;
import com.commerceos.checkout.application.CouponDtos.CouponUsageSummaryResponse;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponDtos.PromotionRuleDto;
import com.commerceos.checkout.application.CouponDtos.UpdateCouponRequest;
import com.commerceos.checkout.domain.Coupon;
import com.commerceos.checkout.domain.CouponCounter;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponInputPolicy;
import com.commerceos.checkout.domain.CouponInputPolicy.NormalizedRuleInput;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.domain.PromotionRule;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.CouponCounterJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Merchant coupon management service enforcing {@code COUPON_MANAGE} RBAC, canonical code
 * uniqueness, scoped catalog product/collection reference verification, optimistic concurrency
 * ({@code If-Match}), safe usage-cap reduction checks, and dual audit records.
 */
@Service
public class CouponService {

    private static final String CURSOR_SCOPE = "merchant_coupons";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final CouponJdbcRepository couponRepository;
    private final CouponCounterJdbcRepository counterRepository;
    private final CatalogReadFacade catalogReadFacade;
    private final CheckoutCursorCodec cursorCodec;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final UsageQuotaPort usageQuotaPort;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public CouponService(
            MerchantAuthorizationGuard authorizationGuard,
            CouponJdbcRepository couponRepository,
            CouponCounterJdbcRepository counterRepository,
            CatalogReadFacade catalogReadFacade,
            CheckoutCursorCodec cursorCodec,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            UsageQuotaPort usageQuotaPort,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.couponRepository = Objects.requireNonNull(couponRepository, "couponRepository must not be null");
        this.counterRepository = Objects.requireNonNull(counterRepository, "counterRepository must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.usageQuotaPort = Objects.requireNonNull(usageQuotaPort, "usageQuotaPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public CouponPageResponse listCoupons(
            AuthenticatedActor actor,
            UUID tenantId,
            CouponStatus statusFilter,
            CouponDiscountType typeFilter,
            String rawCodeQuery,
            String rawCursor,
            Integer rawLimit) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.COUPON_MANAGE);
        int pageSize = normalizeLimit(rawLimit);
        List<FieldViolation> violations = new ArrayList<>();
        String codeQuery = CouponInputPolicy.normalizeOptionalCodeFilter(rawCodeQuery, "/q", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid coupon query filter.", violations);
        }

        String filterFingerprint = buildFilterFingerprint(statusFilter, typeFilter, codeQuery);
        DecodedCursor decoded = cursorCodec.decodeAndVerify(rawCursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<Coupon> rows =
                    couponRepository.listKeyset(tenantId, statusFilter, typeFilter, codeQuery, decoded, pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<Coupon> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            List<UUID> couponIds = pageItems.stream().map(Coupon::id).toList();
            Map<UUID, List<PromotionRule>> rulesByCoupon = couponRepository.findRulesByCouponIds(tenantId, couponIds);
            Map<UUID, CouponCounter> countersByCoupon =
                    counterRepository.findGlobalCountersByCouponIds(tenantId, couponIds);

            List<CouponResponse> items = pageItems.stream()
                    .map(c ->
                            toResponse(c, rulesByCoupon.getOrDefault(c.id(), List.of()), countersByCoupon.get(c.id())))
                    .toList();
            String nextCursor = null;
            if (hasMore && !pageItems.isEmpty()) {
                Coupon tail = pageItems.getLast();
                nextCursor = cursorCodec.encode(tenantId, CURSOR_SCOPE, filterFingerprint, tail.createdAt(), tail.id());
            }
            return new CouponPageResponse(items, nextCursor, hasMore);
        });
    }

    public CouponResponse getCoupon(AuthenticatedActor actor, UUID tenantId, UUID couponId) {
        Objects.requireNonNull(couponId, "couponId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.COUPON_MANAGE);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Coupon coupon = couponRepository
                    .findById(tenantId, couponId)
                    .orElseThrow(() -> CommerceOsException.notFound("Coupon was not found."));
            List<PromotionRule> rules = couponRepository.findRulesByCouponId(tenantId, couponId);
            CouponCounter globalCounter =
                    counterRepository.findGlobalCounter(tenantId, couponId).orElse(null);
            return toResponse(coupon, rules, globalCounter);
        });
    }

    public CouponResponse createCoupon(AuthenticatedActor actor, UUID tenantId, CreateCouponRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.COUPON_MANAGE);

        List<FieldViolation> violations = new ArrayList<>();
        String code = CouponInputPolicy.normalizeRequiredCode(request.code(), "/code", violations);
        String name = CouponInputPolicy.normalizeName(request.name(), "/name", violations);
        String desc = CouponInputPolicy.normalizeDescription(request.description(), "/description", violations);
        boolean appliesToAll = request.appliesToAll() == null || request.appliesToAll();
        if (request.perCustomerCap() != null && Boolean.FALSE.equals(request.verifiedCustomerRequired())) {
            violations.add(new FieldViolation(
                    "/verifiedCustomerRequired",
                    "verifiedCustomerRequired cannot be false when perCustomerCap is configured.",
                    "CONFLICTING_FIELDS"));
        }
        boolean verifiedReq =
                Boolean.TRUE.equals(request.verifiedCustomerRequired()) || request.perCustomerCap() != null;
        CouponStatus status = request.status() != null ? request.status() : CouponStatus.DRAFT;
        List<NormalizedRuleInput> rules = toRuleInputs(request.rules());
        CouponInputPolicy.validateCouponConfiguration(
                request.discountType(),
                request.discountAmountPaise(),
                request.discountRateBps(),
                request.maxDiscountPaise(),
                request.minSubtotalPaise(),
                request.currency(),
                request.validFrom(),
                request.validUntil(),
                request.usageCap(),
                request.perCustomerCap(),
                appliesToAll,
                rules,
                status,
                violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid coupon payload.", violations);
        }

        Instant now = clock.instant();
        Coupon candidate = new Coupon(
                UUID.randomUUID(),
                tenantId,
                code,
                name,
                desc,
                request.discountType(),
                request.discountAmountPaise(),
                request.discountRateBps(),
                request.maxDiscountPaise(),
                request.minSubtotalPaise(),
                Money.INR,
                request.validFrom(),
                request.validUntil(),
                request.usageCap(),
                request.perCustomerCap(),
                appliesToAll,
                verifiedReq,
                status,
                1L,
                now,
                now);

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.COUPON_MANAGE);
            if (candidate.status() == CouponStatus.ACTIVE) {
                usageQuotaPort.reserveUnits(tenantId, QuotaResource.COUPONS, 1L);
            }
            validateCatalogRuleReferencesExist(tenantId, rules);
            insertCouponOrConflict(candidate);
            couponRepository.replaceRules(tenantId, candidate.id(), rules, now);
            counterRepository.ensureGlobalCounterExists(tenantId, candidate.id(), now);

            List<PromotionRule> savedRules = couponRepository.findRulesByCouponId(tenantId, candidate.id());
            CouponCounter globalCounter = counterRepository
                    .findGlobalCounter(tenantId, candidate.id())
                    .orElse(null);

            recordAudit(tenantId, workspace, "COUPON_CREATED", candidate, null, now);
            recordMutationMetric("created");
            return toResponse(candidate, savedRules, globalCounter);
        });
    }

    public CouponResponse updateCoupon(
            AuthenticatedActor actor, UUID tenantId, UUID couponId, long expectedVersion, UpdateCouponRequest request) {
        Objects.requireNonNull(couponId, "couponId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        if (expectedVersion < 1L) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "If-Match version must be a positive integer.");
        }
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.COUPON_MANAGE);

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.COUPON_MANAGE);
            usageQuotaPort.releaseUnits(tenantId, QuotaResource.COUPONS, 0L);

            Coupon current = couponRepository
                    .lockById(tenantId, couponId)
                    .orElseThrow(() -> CommerceOsException.notFound("Coupon was not found."));
            if (current.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED,
                        "Coupon resource has been modified concurrently; refresh ETag before retrying.");
            }
            CouponCounter globalCounter =
                    counterRepository.lockGlobalCounter(tenantId, couponId).orElse(null);
            long globalCommitted = globalCounter != null ? globalCounter.totalCommittedOrdinary() : 0L;
            int maxCustCommitted = counterRepository.findMaxCustomerCommittedUsage(tenantId, couponId);

            List<PromotionRule> currentRules = couponRepository.findRulesByCouponId(tenantId, couponId);
            List<NormalizedRuleInput> nextRules = request.rules() != null
                    ? toRuleInputs(request.rules())
                    : currentRules.stream()
                            .map(r -> new NormalizedRuleInput(r.ruleType(), r.productId(), r.collectionId()))
                            .toList();

            Instant now = clock.instant();
            Coupon merged = mergeAndValidateUpdate(current, request, nextRules);
            CouponInputPolicy.assertLifecycleAndCapUpdateAllowed(
                    current,
                    merged.status(),
                    merged.usageCap(),
                    merged.perCustomerCap(),
                    globalCommitted,
                    maxCustCommitted);

            if (request.rules() != null) {
                validateCatalogRuleReferencesExist(tenantId, nextRules);
            }

            Coupon toSave = new Coupon(
                    merged.id(),
                    merged.tenantId(),
                    merged.normalizedCode(),
                    merged.name(),
                    merged.description(),
                    merged.discountType(),
                    merged.discountAmountPaise(),
                    merged.discountRateBps(),
                    merged.maxDiscountPaise(),
                    merged.minSubtotalPaise(),
                    merged.currency(),
                    merged.validFrom(),
                    merged.validUntil(),
                    merged.usageCap(),
                    merged.perCustomerCap(),
                    merged.appliesToAll(),
                    merged.verifiedCustomerRequired(),
                    merged.status(),
                    current.version() + 1L,
                    current.createdAt(),
                    now);
            updateCouponOrConflict(toSave, expectedVersion);
            if (current.status() != CouponStatus.ACTIVE && toSave.status() == CouponStatus.ACTIVE) {
                usageQuotaPort.reserveUnits(tenantId, QuotaResource.COUPONS, 1L);
            } else if (current.status() == CouponStatus.ACTIVE && toSave.status() != CouponStatus.ACTIVE) {
                usageQuotaPort.releaseUnits(tenantId, QuotaResource.COUPONS, 1L);
            }
            if (request.rules() != null) {
                couponRepository.replaceRules(tenantId, couponId, nextRules, now);
            }
            List<PromotionRule> updatedRules = couponRepository.findRulesByCouponId(tenantId, couponId);
            String auditAction = resolveAuditAction(current.status(), toSave.status());
            recordAudit(tenantId, workspace, auditAction, toSave, current, now);
            recordMutationMetric(auditAction.toLowerCase(java.util.Locale.ROOT));
            return toResponse(toSave, updatedRules, globalCounter);
        });
    }

    private Coupon mergeAndValidateUpdate(
            Coupon current, UpdateCouponRequest request, List<NormalizedRuleInput> rules) {
        List<FieldViolation> violations = new ArrayList<>();
        String nextCode = resolveNextCode(current, request.code(), violations);
        String nextName = request.name() != null
                ? CouponInputPolicy.normalizeName(request.name(), "/name", violations)
                : current.name();
        String nextDesc = resolveClearedOrUpdatedString(
                request.clearDescription(), request.description(), current.description(), violations);
        CouponDiscountType nextType = request.discountType() != null ? request.discountType() : current.discountType();
        Long nextAmount = resolveAmountPaise(nextType, request.discountAmountPaise(), current.discountAmountPaise());
        Integer nextRate = resolveRateBps(nextType, request.discountRateBps(), current.discountRateBps());
        Long nextMaxDisc = resolveMaxDiscount(
                nextType,
                request.clearMaxDiscount(),
                request.maxDiscountPaise(),
                current.maxDiscountPaise(),
                violations);
        Long nextMinSub = resolveClearedOrUpdated(
                request.clearMinSubtotal(),
                request.minSubtotalPaise(),
                current.minSubtotalPaise(),
                "/minSubtotalPaise",
                violations);
        Instant nextFrom = request.validFrom() != null ? request.validFrom() : current.validFrom();
        Instant nextUntil = resolveClearedOrUpdated(
                request.clearValidUntil(), request.validUntil(), current.validUntil(), "/validUntil", violations);
        Integer nextUsageCap = resolveClearedOrUpdated(
                request.clearUsageCap(), request.usageCap(), current.usageCap(), "/usageCap", violations);
        Integer nextPerCustCap = resolveClearedOrUpdated(
                request.clearPerCustomerCap(),
                request.perCustomerCap(),
                current.perCustomerCap(),
                "/perCustomerCap",
                violations);
        boolean nextAll = request.appliesToAll() != null ? request.appliesToAll() : current.appliesToAll();
        if (nextPerCustCap != null && Boolean.FALSE.equals(request.verifiedCustomerRequired())) {
            violations.add(new FieldViolation(
                    "/verifiedCustomerRequired",
                    "verifiedCustomerRequired cannot be false when perCustomerCap is configured.",
                    "CONFLICTING_FIELDS"));
        }
        boolean nextVerified = nextPerCustCap != null
                || (request.verifiedCustomerRequired() != null
                        ? request.verifiedCustomerRequired()
                        : current.verifiedCustomerRequired());
        CouponStatus nextStatus = request.status() != null ? request.status() : current.status();

        CouponInputPolicy.validateCouponConfiguration(
                nextType,
                nextAmount,
                nextRate,
                nextMaxDisc,
                nextMinSub,
                current.currency(),
                nextFrom,
                nextUntil,
                nextUsageCap,
                nextPerCustCap,
                nextAll,
                rules,
                nextStatus,
                violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid coupon update payload.", violations);
        }
        return new Coupon(
                current.id(),
                current.tenantId(),
                nextCode,
                nextName,
                nextDesc,
                nextType,
                nextAmount,
                nextRate,
                nextMaxDisc,
                nextMinSub,
                current.currency(),
                nextFrom,
                nextUntil,
                nextUsageCap,
                nextPerCustCap,
                nextAll,
                nextVerified,
                nextStatus,
                current.version(),
                current.createdAt(),
                current.updatedAt());
    }

    private static String resolveNextCode(Coupon current, String rawCode, List<FieldViolation> violations) {
        if (rawCode == null) {
            return current.normalizedCode();
        }
        if (current.status() != CouponStatus.DRAFT) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Active coupon codes cannot be renamed; archive instead.");
        }
        return CouponInputPolicy.normalizeRequiredCode(rawCode, "/code", violations);
    }

    private static String resolveClearedOrUpdatedString(
            Boolean clear, String requested, String existing, List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(clear) && requested != null) {
            violations.add(new FieldViolation(
                    "/description",
                    "Cannot supply description and clearDescription=true together.",
                    "CONFLICTING_FIELDS"));
            return existing;
        }
        if (Boolean.TRUE.equals(clear)) {
            return null;
        }
        return requested == null
                ? existing
                : CouponInputPolicy.normalizeDescription(requested, "/description", violations);
    }

    private static <T> T resolveClearedOrUpdated(
            Boolean clear, T requested, T existing, String pointer, List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(clear) && requested != null) {
            violations.add(new FieldViolation(
                    pointer, "Cannot supply value and corresponding clear flag together.", "CONFLICTING_FIELDS"));
            return existing;
        }
        if (Boolean.TRUE.equals(clear)) {
            return null;
        }
        return requested != null ? requested : existing;
    }

    private static Long resolveAmountPaise(CouponDiscountType type, Long requested, Long existing) {
        if (requested != null) {
            return requested;
        }
        return type == CouponDiscountType.FIXED ? existing : null;
    }

    private static Integer resolveRateBps(CouponDiscountType type, Integer requested, Integer existing) {
        if (requested != null) {
            return requested;
        }
        return type == CouponDiscountType.PERCENTAGE ? existing : null;
    }

    private static Long resolveMaxDiscount(
            CouponDiscountType type, Boolean clear, Long requested, Long existing, List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(clear) && requested != null) {
            violations.add(new FieldViolation(
                    "/maxDiscountPaise",
                    "Cannot supply maxDiscountPaise and clearMaxDiscount=true together.",
                    "CONFLICTING_FIELDS"));
            return existing;
        }
        if (Boolean.TRUE.equals(clear)) {
            return null;
        }
        if (requested != null) {
            return requested;
        }
        return type == CouponDiscountType.PERCENTAGE ? existing : null;
    }

    private void validateCatalogRuleReferencesExist(UUID tenantId, List<NormalizedRuleInput> rules) {
        if (rules == null || rules.isEmpty()) {
            return;
        }
        List<UUID> productIds = rules.stream()
                .map(NormalizedRuleInput::productId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (!productIds.isEmpty()) {
            Set<UUID> existing = catalogReadFacade.findExistingNonArchivedProductIds(tenantId, productIds);
            if (!existing.containsAll(productIds)) {
                throw CommerceOsException.validationFailed(
                        "One or more referenced products do not exist or are archived in this tenant.",
                        List.of(new FieldViolation(
                                "/rules", "Unknown or archived productId in promotion rules.", "INVALID_PRODUCT")));
            }
        }
        List<UUID> collectionIds = rules.stream()
                .map(NormalizedRuleInput::collectionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (!collectionIds.isEmpty()) {
            Set<UUID> existingCols = catalogReadFacade.findExistingNonArchivedCollectionIds(tenantId, collectionIds);
            if (!existingCols.containsAll(collectionIds)) {
                throw CommerceOsException.validationFailed(
                        "One or more referenced collections do not exist or are archived in this tenant.",
                        List.of(new FieldViolation(
                                "/rules",
                                "Unknown or archived collectionId in promotion rules.",
                                "INVALID_COLLECTION")));
            }
        }
    }

    private void insertCouponOrConflict(Coupon coupon) {
        try {
            couponRepository.insertCoupon(coupon);
        } catch (DuplicateKeyException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "An active or draft coupon with code " + coupon.normalizedCode() + " already exists.");
        } catch (DataIntegrityViolationException ex) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Coupon configuration conflicts with schema rules.");
        }
    }

    private void updateCouponOrConflict(Coupon updated, long expectedVersion) {
        try {
            if (couponRepository.updateCouponWithVersion(updated, expectedVersion) != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED,
                        "Coupon resource has been modified concurrently; refresh ETag before retrying.");
            }
        } catch (DuplicateKeyException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "An active or draft coupon with code " + updated.normalizedCode() + " already exists.");
        }
    }

    private void recordAudit(
            UUID tenantId,
            AuthorizedMerchantWorkspace workspace,
            String action,
            Coupon current,
            Coupon previous,
            Instant now) {
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("couponId", current.id().toString());
        diff.put("normalizedCode", current.normalizedCode());
        diff.put("discountType", current.discountType().name());
        diff.put("status", current.status().name());
        if (current.usageCap() != null) {
            diff.put("usageCap", current.usageCap());
        }
        if (current.perCustomerCap() != null) {
            diff.put("perCustomerCap", current.perCustomerCap());
        }
        if (previous != null) {
            diff.put("previousStatus", previous.status().name());
        }
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "merchant:" + workspace.merchantUserId(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "coupon:" + current.id(),
                AuditResult.SUCCESS,
                diff,
                now,
                MDC.get("traceId")));
    }

    private static String resolveAuditAction(CouponStatus from, CouponStatus to) {
        if (to == CouponStatus.ARCHIVED && from != CouponStatus.ARCHIVED) {
            return "COUPON_ARCHIVED";
        }
        if (to == CouponStatus.ACTIVE && from == CouponStatus.DRAFT) {
            return "COUPON_ACTIVATED";
        }
        if (to == CouponStatus.DRAFT && from == CouponStatus.ACTIVE) {
            return "COUPON_DEACTIVATED";
        }
        return "COUPON_UPDATED";
    }

    private static List<NormalizedRuleInput> toRuleInputs(List<PromotionRuleDto> rawRules) {
        if (rawRules == null) {
            return List.of();
        }
        return rawRules.stream()
                .map(r -> r == null ? null : new NormalizedRuleInput(r.ruleType(), r.productId(), r.collectionId()))
                .toList();
    }

    private static CouponResponse toResponse(Coupon coupon, List<PromotionRule> rules, CouponCounter globalCounter) {
        int resCount = globalCounter == null ? 0 : globalCounter.reservedCount();
        int redCount = globalCounter == null ? 0 : globalCounter.redeemedCount();
        int ovCount = globalCounter == null ? 0 : globalCounter.overageRedeemedCount();
        Integer rem = globalCounter == null ? coupon.usageCap() : globalCounter.remainingCapacity(coupon.usageCap());
        List<PromotionRuleDto> ruleDtos = rules.stream()
                .map(r -> new PromotionRuleDto(r.ruleType(), r.productId(), r.collectionId()))
                .toList();
        return new CouponResponse(
                coupon.id(),
                coupon.tenantId(),
                coupon.normalizedCode(),
                coupon.name(),
                coupon.description(),
                coupon.discountType(),
                coupon.discountAmountPaise(),
                coupon.discountRateBps(),
                coupon.maxDiscountPaise(),
                coupon.minSubtotalPaise(),
                coupon.currency(),
                coupon.validFrom(),
                coupon.validUntil(),
                coupon.usageCap(),
                coupon.perCustomerCap(),
                coupon.appliesToAll(),
                coupon.verifiedCustomerRequired(),
                coupon.status(),
                coupon.version(),
                ruleDtos,
                new CouponUsageSummaryResponse(resCount, redCount, ovCount, rem),
                coupon.createdAt(),
                coupon.updatedAt());
    }

    private static int normalizeLimit(Integer rawLimit) {
        if (rawLimit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (rawLimit < 1 || rawLimit > MAX_PAGE_SIZE) {
            throw CommerceOsException.validationFailed(
                    "limit must be between 1 and " + MAX_PAGE_SIZE + ".",
                    List.of(new FieldViolation("/limit", "Invalid pagination limit.", "INVALID_LIMIT")));
        }
        return rawLimit;
    }

    private static String buildFilterFingerprint(
            CouponStatus status, CouponDiscountType discountType, String codeQuery) {
        return (status == null ? "*" : status.name())
                + ":"
                + (discountType == null ? "*" : discountType.name())
                + ":"
                + (codeQuery == null ? "*" : codeQuery);
    }

    private void recordMutationMetric(String action) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.checkout.coupon.mutations", "action", action)
                    .increment();
        }
    }
}
