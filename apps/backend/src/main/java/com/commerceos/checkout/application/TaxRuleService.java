package com.commerceos.checkout.application;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.TaxRuleDtos.CreateTaxRuleRequest;
import com.commerceos.checkout.application.TaxRuleDtos.TaxRulePageResponse;
import com.commerceos.checkout.application.TaxRuleDtos.TaxRuleResponse;
import com.commerceos.checkout.application.TaxRuleDtos.UpdateTaxRuleRequest;
import com.commerceos.checkout.domain.TaxRule;
import com.commerceos.checkout.domain.TaxRuleInputPolicy;
import com.commerceos.checkout.domain.TaxRuleStatus;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.TaxRuleJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.shared.web.KeysetCursorCodec.DecodedCursor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Merchant tax-rule management service enforcing {@code TAX_MANAGE} authorization,
 * sorted bucket advisory locking against concurrent overlaps, forward-only effective-rule
 * immutability, {@code If-Match} optimistic concurrency, and {@code AuditRecorder} diffs.
 */
@Service
public class TaxRuleService {

    private static final String CURSOR_SCOPE = "merchant_tax_rules";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TaxRuleJdbcRepository taxRuleRepository;
    private final CheckoutCursorCodec cursorCodec;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    public TaxRuleService(
            MerchantAuthorizationGuard authorizationGuard,
            TaxRuleJdbcRepository taxRuleRepository,
            CheckoutCursorCodec cursorCodec,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            Clock clock,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.taxRuleRepository = Objects.requireNonNull(taxRuleRepository, "taxRuleRepository must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public TaxRulePageResponse listTaxRules(
            AuthenticatedActor actor,
            UUID tenantId,
            ProductTaxClass taxClassFilter,
            TaxRuleStatus statusFilter,
            String rawHsnFilter,
            String rawCursor,
            Integer rawLimit) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.TAX_MANAGE);
        int pageSize = normalizeLimit(rawLimit);
        List<FieldViolation> violations = new ArrayList<>();
        String hsnFilter = TaxRuleInputPolicy.normalizeHsnOrNull(rawHsnFilter, "/hsnCode", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid tax rule filter.", violations);
        }

        String filterFingerprint = buildFilterFingerprint(taxClassFilter, statusFilter, hsnFilter);
        DecodedCursor decoded = cursorCodec.decodeAndVerify(rawCursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        List<TaxRule> rows = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> taxRuleRepository.listKeyset(
                        tenantId,
                        taxClassFilter,
                        statusFilter,
                        hsnFilter,
                        decoded != null ? decoded.timestamp() : null,
                        decoded != null ? decoded.id() : null,
                        pageSize + 1));

        boolean hasMore = rows.size() > pageSize;
        List<TaxRule> pageRows = hasMore ? rows.subList(0, pageSize) : rows;
        String nextCursor = null;
        if (hasMore && !pageRows.isEmpty()) {
            TaxRule last = pageRows.getLast();
            nextCursor = cursorCodec.encode(tenantId, CURSOR_SCOPE, filterFingerprint, last.createdAt(), last.id());
        }
        return new TaxRulePageResponse(
                pageRows.stream().map(TaxRuleService::toResponse).toList(), nextCursor, hasMore);
    }

    public TaxRuleResponse getTaxRule(AuthenticatedActor actor, UUID tenantId, UUID taxRuleId) {
        Objects.requireNonNull(taxRuleId, "taxRuleId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.TAX_MANAGE);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            TaxRule rule = taxRuleRepository
                    .findById(tenantId, taxRuleId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tax rule was not found."));
            return toResponse(rule);
        });
    }

    public TaxRuleResponse createTaxRule(AuthenticatedActor actor, UUID tenantId, CreateTaxRuleRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.TAX_MANAGE);
        Instant now = clock.instant();

        TaxRule candidate = validateAndBuildForCreate(tenantId, request, now);

        TaxRule saved = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.TAX_MANAGE);

            if (candidate.status() == TaxRuleStatus.ACTIVE) {
                String lockKey = TaxRuleInputPolicy.bucketLockKey(tenantId, candidate.taxClass(), candidate.hsnCode());
                taxRuleRepository.acquireBucketAdvisoryLock(tenantId, lockKey);
                List<TaxRule> activeInBucket = taxRuleRepository.lockActiveInBucketForUpdate(
                        tenantId, candidate.taxClass(), candidate.hsnCode());
                assertNoOverlap(candidate, activeInBucket);
            }

            try {
                taxRuleRepository.insert(candidate);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("An equivalent active tax rule already exists.");
            }

            recordAudit(workspace.merchantUserId(), "TAX_RULE_CREATED", candidate, now);
            return candidate;
        });

        recordMutationMetric("create");
        return toResponse(saved);
    }

    public TaxRuleResponse updateTaxRule(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID taxRuleId,
            long expectedVersion,
            UpdateTaxRuleRequest request) {
        Objects.requireNonNull(taxRuleId, "taxRuleId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.TAX_MANAGE);
        Instant now = clock.instant();

        TaxRule saved = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.TAX_MANAGE);

            TaxRule initialRead = taxRuleRepository
                    .findById(tenantId, taxRuleId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tax rule was not found."));

            String oldBucket =
                    TaxRuleInputPolicy.bucketLockKey(tenantId, initialRead.taxClass(), initialRead.hsnCode());
            TaxRule preCandidate = validateAndMergeForUpdate(initialRead, request, now);
            String newBucket =
                    TaxRuleInputPolicy.bucketLockKey(tenantId, preCandidate.taxClass(), preCandidate.hsnCode());
            acquireSortedBucketLocks(tenantId, oldBucket, newBucket);

            TaxRule current = taxRuleRepository
                    .lockById(tenantId, taxRuleId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tax rule was not found."));
            if (current.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Tax rule ETag mismatch; reload and retry.");
            }

            TaxRule candidate = validateAndMergeForUpdate(current, request, now);
            TaxRuleInputPolicy.assertMutableTransitionAllowed(current, candidate, now);

            if (candidate.status() == TaxRuleStatus.ACTIVE) {
                List<TaxRule> activeInBucket = taxRuleRepository.lockActiveInBucketForUpdate(
                        tenantId, candidate.taxClass(), candidate.hsnCode());
                assertNoOverlap(candidate, activeInBucket);
            }

            try {
                int updated = taxRuleRepository.updateWithVersion(candidate, expectedVersion);
                if (updated != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED, "Concurrent tax rule update detected.");
                }
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("An equivalent active tax rule already exists.");
            }

            TaxRule persisted = taxRuleRepository
                    .findById(tenantId, taxRuleId)
                    .orElseThrow(() -> CommerceOsException.notFound("Tax rule was not found."));
            String action = persisted.status() == TaxRuleStatus.ARCHIVED && current.status() != TaxRuleStatus.ARCHIVED
                    ? "TAX_RULE_ARCHIVED"
                    : "TAX_RULE_UPDATED";
            recordAudit(workspace.merchantUserId(), action, persisted, now);
            return persisted;
        });

        recordMutationMetric("update");
        return toResponse(saved);
    }

    private static TaxRule validateAndBuildForCreate(UUID tenantId, CreateTaxRuleRequest request, Instant now) {
        List<FieldViolation> violations = new ArrayList<>();
        String hsnCode = TaxRuleInputPolicy.normalizeHsnOrNull(request.hsnCode(), "/hsnCode", violations);
        long minPrice = request.minUnitPricePaise() != null ? request.minUnitPricePaise() : 0L;
        int rateBps = request.gstRateBps() != null ? request.gstRateBps() : -1;
        TaxRuleStatus status = request.status() != null ? request.status() : TaxRuleStatus.ACTIVE;
        if (status == TaxRuleStatus.ARCHIVED) {
            violations.add(new FieldViolation(
                    "/status", "Tax rules cannot be created directly in ARCHIVED status.", "INVALID_INITIAL_STATUS"));
        }
        TaxRuleInputPolicy.validateRuleFields(
                request.taxClass(),
                hsnCode,
                minPrice,
                request.maxUnitPricePaise(),
                rateBps,
                request.effectiveFrom(),
                request.effectiveTo(),
                status,
                violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Tax rule validation failed.", violations);
        }
        return new TaxRule(
                UUID.randomUUID(),
                tenantId,
                request.taxClass(),
                hsnCode,
                minPrice,
                request.maxUnitPricePaise(),
                rateBps,
                request.effectiveFrom(),
                request.effectiveTo(),
                status,
                1L,
                now,
                now);
    }

    private static TaxRule validateAndMergeForUpdate(TaxRule current, UpdateTaxRuleRequest request, Instant now) {
        List<FieldViolation> violations = new ArrayList<>();
        ProductTaxClass taxClass = request.taxClass() != null ? request.taxClass() : current.taxClass();
        String hsnCode = resolveOptionalHsn(current.hsnCode(), request, violations);
        long minPrice = request.minUnitPricePaise() != null ? request.minUnitPricePaise() : current.minUnitPricePaise();
        Long maxPrice = resolveOptionalMaxPrice(current.maxUnitPricePaise(), request, violations);
        int rateBps = request.gstRateBps() != null ? request.gstRateBps() : current.gstRateBps();
        Instant effFrom = request.effectiveFrom() != null ? request.effectiveFrom() : current.effectiveFrom();
        Instant effTo = resolveOptionalEffectiveTo(current.effectiveTo(), request, violations);
        TaxRuleStatus status = request.status() != null ? request.status() : current.status();

        TaxRuleInputPolicy.validateRuleFields(
                taxClass, hsnCode, minPrice, maxPrice, rateBps, effFrom, effTo, status, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Tax rule validation failed.", violations);
        }

        return new TaxRule(
                current.id(),
                current.tenantId(),
                taxClass,
                hsnCode,
                minPrice,
                maxPrice,
                rateBps,
                effFrom,
                effTo,
                status,
                current.version() + 1,
                current.createdAt(),
                now);
    }

    private static String resolveOptionalHsn(
            String currentHsn, UpdateTaxRuleRequest request, List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(request.clearHsnCode()) && request.hsnCode() != null) {
            violations.add(new FieldViolation(
                    "/hsnCode", "Cannot supply hsnCode and clearHsnCode=true together.", "CONFLICTING_FIELDS"));
            return currentHsn;
        }
        if (Boolean.TRUE.equals(request.clearHsnCode())) {
            return null;
        }
        if (request.hsnCode() != null) {
            return TaxRuleInputPolicy.normalizeHsnOrNull(request.hsnCode(), "/hsnCode", violations);
        }
        return currentHsn;
    }

    private static Long resolveOptionalMaxPrice(
            Long currentMax, UpdateTaxRuleRequest request, List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(request.clearMaxUnitPricePaise()) && request.maxUnitPricePaise() != null) {
            violations.add(new FieldViolation(
                    "/maxUnitPricePaise",
                    "Cannot supply maxUnitPricePaise and clearMaxUnitPricePaise=true together.",
                    "CONFLICTING_FIELDS"));
            return currentMax;
        }
        if (Boolean.TRUE.equals(request.clearMaxUnitPricePaise())) {
            return null;
        }
        return request.maxUnitPricePaise() != null ? request.maxUnitPricePaise() : currentMax;
    }

    private static Instant resolveOptionalEffectiveTo(
            Instant currentEffTo, UpdateTaxRuleRequest request, List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(request.clearEffectiveTo()) && request.effectiveTo() != null) {
            violations.add(new FieldViolation(
                    "/effectiveTo",
                    "Cannot supply effectiveTo and clearEffectiveTo=true together.",
                    "CONFLICTING_FIELDS"));
            return currentEffTo;
        }
        if (Boolean.TRUE.equals(request.clearEffectiveTo())) {
            return null;
        }
        return request.effectiveTo() != null ? request.effectiveTo() : currentEffTo;
    }

    private void acquireSortedBucketLocks(UUID tenantId, String firstKey, String secondKey) {
        if (firstKey.equals(secondKey)) {
            taxRuleRepository.acquireBucketAdvisoryLock(tenantId, firstKey);
        } else if (firstKey.compareTo(secondKey) < 0) {
            taxRuleRepository.acquireBucketAdvisoryLock(tenantId, firstKey);
            taxRuleRepository.acquireBucketAdvisoryLock(tenantId, secondKey);
        } else {
            taxRuleRepository.acquireBucketAdvisoryLock(tenantId, secondKey);
            taxRuleRepository.acquireBucketAdvisoryLock(tenantId, firstKey);
        }
    }

    private static void assertNoOverlap(TaxRule candidate, List<TaxRule> existingActive) {
        for (TaxRule other : existingActive) {
            if (other.id().equals(candidate.id())) {
                continue;
            }
            if (TaxRuleInputPolicy.rulesOverlap(candidate, other)) {
                throw CommerceOsException.conflict(
                        "Active tax rule overlaps an existing active rule for the same taxClass, HSN, price band, and effective period.");
            }
        }
    }

    private static int normalizeLimit(Integer rawLimit) {
        if (rawLimit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (rawLimit < 1 || rawLimit > MAX_PAGE_SIZE) {
            throw CommerceOsException.validationFailed(
                    "Invalid pagination limit.",
                    List.of(new FieldViolation(
                            "/limit", "Limit must be between 1 and " + MAX_PAGE_SIZE + ".", "INVALID_LIMIT")));
        }
        return rawLimit;
    }

    private static String buildFilterFingerprint(
            ProductTaxClass taxClassFilter, TaxRuleStatus statusFilter, String hsnFilter) {
        return "taxClass="
                + (taxClassFilter == null ? "" : taxClassFilter.name())
                + ";status="
                + (statusFilter == null ? "" : statusFilter.name())
                + ";hsn="
                + (hsnFilter == null ? "" : hsnFilter);
    }

    private void recordAudit(UUID actorUserId, String action, TaxRule rule, Instant now) {
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("taxClass", rule.taxClass().name());
        diff.put("hsnCode", rule.hsnCode());
        diff.put("minUnitPricePaise", rule.minUnitPricePaise());
        diff.put("maxUnitPricePaise", rule.maxUnitPricePaise());
        diff.put("gstRateBps", rule.gstRateBps());
        diff.put("effectiveFrom", rule.effectiveFrom().toString());
        diff.put(
                "effectiveTo",
                rule.effectiveTo() == null ? null : rule.effectiveTo().toString());
        diff.put("status", rule.status().name());
        diff.put("version", rule.version());

        auditRecorder.recordTenant(new TenantAuditEntry(
                rule.tenantId(),
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "tax_rule:" + rule.id(),
                AuditResult.SUCCESS,
                diff,
                now,
                MDC.get("traceId")));
    }

    private void recordMutationMetric(String operation) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("commerceos.checkout.tax_rules.mutations")
                .tag("operation", operation)
                .register(meterRegistry)
                .increment();
    }

    private static TaxRuleResponse toResponse(TaxRule r) {
        return new TaxRuleResponse(
                r.id(),
                r.taxClass(),
                r.hsnCode(),
                r.minUnitPricePaise(),
                r.maxUnitPricePaise(),
                r.gstRateBps(),
                r.effectiveFrom(),
                r.effectiveTo(),
                r.status(),
                r.version(),
                r.createdAt(),
                r.updatedAt());
    }
}
