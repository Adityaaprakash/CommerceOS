package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogDtos.CreateSizeGuideRequest;
import com.commerceos.catalog.application.CatalogDtos.SizeGuidePageResponse;
import com.commerceos.catalog.application.CatalogDtos.SizeGuideResponse;
import com.commerceos.catalog.application.CatalogDtos.UpdateSizeGuideRequest;
import com.commerceos.catalog.domain.CatalogInputPolicy;
import com.commerceos.catalog.domain.MeasurementUnit;
import com.commerceos.catalog.domain.SizeGuide;
import com.commerceos.catalog.domain.SizeGuideMeasurements;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedCursor;
import com.commerceos.catalog.internal.persistence.SizeGuideJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application service for tenant-scoped reusable size-guide templates.
 */
@Service
public class SizeGuideService {

    private static final String CURSOR_SCOPE = "SIZE_GUIDES";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final SizeGuideJdbcRepository sizeGuideRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CatalogCursorCodec cursorCodec;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public SizeGuideService(
            MerchantAuthorizationGuard authorizationGuard,
            SizeGuideJdbcRepository sizeGuideRepository,
            TenantTransactionExecutor tenantTxExecutor,
            CatalogCursorCodec cursorCodec,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.sizeGuideRepository = Objects.requireNonNull(sizeGuideRepository, "sizeGuideRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public SizeGuidePageResponse listSizeGuides(
            AuthenticatedActor actor, UUID tenantId, Boolean activeFilter, String cursor, Integer limit) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        int pageSize = normalizeLimit(limit);
        String filterFingerprint = "active=" + activeFilter;
        DecodedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        List<SizeGuide> rows = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> sizeGuideRepository.listKeyset(
                        tenantId,
                        activeFilter,
                        decoded == null ? null : decoded.createdAt(),
                        decoded == null ? null : decoded.id(),
                        pageSize + 1));

        boolean hasMore = rows.size() > pageSize;
        List<SizeGuide> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
        String nextCursor = hasMore
                ? cursorCodec.encode(
                        tenantId,
                        CURSOR_SCOPE,
                        filterFingerprint,
                        pageItems.getLast().createdAt(),
                        pageItems.getLast().id())
                : null;
        return new SizeGuidePageResponse(
                pageItems.stream().map(CatalogMapper::toSizeGuideResponse).toList(), nextCursor, hasMore);
    }

    public SizeGuideResponse getSizeGuide(AuthenticatedActor actor, UUID tenantId, UUID sizeGuideId) {
        Objects.requireNonNull(sizeGuideId, "sizeGuideId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        SizeGuide guide = tenantTxExecutor
                .executeInTenantReadOnlyTransaction(tenantId, () -> sizeGuideRepository.findById(tenantId, sizeGuideId))
                .orElseThrow(() -> CommerceOsException.notFound("Size guide was not found."));
        return CatalogMapper.toSizeGuideResponse(guide);
    }

    public SizeGuideResponse createSizeGuide(AuthenticatedActor actor, UUID tenantId, CreateSizeGuideRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        SizeGuide validatedDraft = validateNewSizeGuide(tenantId, request, clock.instant());
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);

        SizeGuide created = txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            try {
                sizeGuideRepository.insert(validatedDraft);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("A size guide with this code already exists in this workspace.");
            }
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "SIZE_GUIDE_CREATED",
                    validatedDraft.id(),
                    Map.of(
                            "code", validatedDraft.code(),
                            "unitDefault", validatedDraft.unitDefault().name(),
                            "active", validatedDraft.active()),
                    validatedDraft.createdAt());
            return validatedDraft;
        });
        return CatalogMapper.toSizeGuideResponse(created);
    }

    public SizeGuideResponse updateSizeGuide(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID sizeGuideId,
            long expectedVersion,
            UpdateSizeGuideRequest request) {
        Objects.requireNonNull(sizeGuideId, "sizeGuideId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        SizeGuide updated = txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);

            SizeGuide existing = sizeGuideRepository
                    .lockById(tenantId, sizeGuideId)
                    .orElseThrow(() -> CommerceOsException.notFound("Size guide was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Size guide ETag version mismatch; reload and retry.");
            }

            List<String> changedFields = new ArrayList<>();
            SizeGuide candidate = applyAndValidateUpdates(existing, request, now, changedFields);

            try {
                int rows = sizeGuideRepository.updateWithVersion(candidate, expectedVersion);
                if (rows != 1) {
                    throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Concurrent modification detected.");
                }
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("A size guide with this code already exists in this workspace.");
            }

            Map<String, Object> auditMeta = new LinkedHashMap<>();
            auditMeta.put("code", candidate.code());
            auditMeta.put("active", candidate.active());
            auditMeta.put("version", candidate.version());
            auditMeta.put("changedFields", List.copyOf(changedFields));
            recordAudit(tenantId, workspace.merchantUserId(), "SIZE_GUIDE_UPDATED", sizeGuideId, auditMeta, now);
            return candidate;
        });
        return CatalogMapper.toSizeGuideResponse(updated);
    }

    private static SizeGuide validateNewSizeGuide(UUID tenantId, CreateSizeGuideRequest request, Instant now) {
        List<FieldViolation> violations = new ArrayList<>();
        String code = CatalogInputPolicy.normalizeCode(request.code(), "/code", violations);
        String title = CatalogInputPolicy.normalizeSingleLineText(
                request.title(), "/title", "Title", CatalogInputPolicy.MAX_SIZE_GUIDE_TITLE_LENGTH, true, violations);
        MeasurementUnit unit = request.unitDefault();
        if (unit == null) {
            violations.add(new FieldViolation("/unitDefault", "Default measurement unit is required.", "REQUIRED"));
        }
        SizeGuideMeasurements measurements = SizeGuideMeasurements.normalizeAndValidate(
                CatalogMapper.toDomainMeasurements(request.measurements()), "/measurements", violations);
        String fitNotes = CatalogInputPolicy.normalizeMultiLineText(
                request.fitNotes(), "/fitNotes", "Fit notes", CatalogInputPolicy.MAX_FIT_NOTES_LENGTH, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Size guide validation failed.", violations);
        }
        boolean active = request.active() == null || request.active();
        return new SizeGuide(
                UUID.randomUUID(), tenantId, code, title, unit, measurements, fitNotes, active, 1L, now, now);
    }

    private static SizeGuide applyAndValidateUpdates(
            SizeGuide existing, UpdateSizeGuideRequest request, Instant now, List<String> changedFields) {
        List<FieldViolation> violations = new ArrayList<>();

        String code = updateCode(existing, request, violations, changedFields);
        String title = updateTitle(existing, request, violations, changedFields);
        MeasurementUnit unit = updateUnit(existing, request, changedFields);
        if (unit != existing.unitDefault() && request.measurements() == null) {
            violations.add(new FieldViolation(
                    "/measurements",
                    "Replacement measurements are required when changing a size guide's default unit.",
                    "UNIT_CHANGE_REQUIRES_MEASUREMENTS"));
        }
        SizeGuideMeasurements measurements = updateMeasurements(existing, request, violations, changedFields);
        String fitNotes = updateFitNotes(existing, request, violations, changedFields);
        boolean active = updateActive(existing, request, changedFields);

        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Size guide validation failed.", violations);
        }

        return new SizeGuide(
                existing.id(),
                existing.tenantId(),
                code,
                title,
                unit,
                measurements,
                fitNotes,
                active,
                existing.version() + 1L,
                existing.createdAt(),
                now);
    }

    private static String updateCode(
            SizeGuide existing, UpdateSizeGuideRequest request, List<FieldViolation> violations, List<String> changed) {
        if (request.code() == null) {
            return existing.code();
        }
        String next = CatalogInputPolicy.normalizeCode(request.code(), "/code", violations);
        if (!Objects.equals(next, existing.code())) {
            changed.add("code");
        }
        return next;
    }

    private static String updateTitle(
            SizeGuide existing, UpdateSizeGuideRequest request, List<FieldViolation> violations, List<String> changed) {
        if (request.title() == null) {
            return existing.title();
        }
        String next = CatalogInputPolicy.normalizeSingleLineText(
                request.title(), "/title", "Title", CatalogInputPolicy.MAX_SIZE_GUIDE_TITLE_LENGTH, true, violations);
        if (!Objects.equals(next, existing.title())) {
            changed.add("title");
        }
        return next;
    }

    private static MeasurementUnit updateUnit(
            SizeGuide existing, UpdateSizeGuideRequest request, List<String> changed) {
        if (request.unitDefault() == null) {
            return existing.unitDefault();
        }
        if (request.unitDefault() != existing.unitDefault()) {
            changed.add("unitDefault");
        }
        return request.unitDefault();
    }

    private static SizeGuideMeasurements updateMeasurements(
            SizeGuide existing, UpdateSizeGuideRequest request, List<FieldViolation> violations, List<String> changed) {
        if (request.measurements() == null) {
            return existing.measurements();
        }
        SizeGuideMeasurements next = SizeGuideMeasurements.normalizeAndValidate(
                CatalogMapper.toDomainMeasurements(request.measurements()), "/measurements", violations);
        changed.add("measurements");
        return next;
    }

    private static String updateFitNotes(
            SizeGuide existing, UpdateSizeGuideRequest request, List<FieldViolation> violations, List<String> changed) {
        if (Boolean.TRUE.equals(request.clearFitNotes())) {
            if (existing.fitNotes() != null) {
                changed.add("fitNotes");
            }
            return null;
        }
        if (request.fitNotes() == null) {
            return existing.fitNotes();
        }
        String next = CatalogInputPolicy.normalizeMultiLineText(
                request.fitNotes(), "/fitNotes", "Fit notes", CatalogInputPolicy.MAX_FIT_NOTES_LENGTH, violations);
        if (!Objects.equals(next, existing.fitNotes())) {
            changed.add("fitNotes");
        }
        return next;
    }

    private static boolean updateActive(SizeGuide existing, UpdateSizeGuideRequest request, List<String> changed) {
        if (request.active() == null) {
            return existing.active();
        }
        if (request.active() != existing.active()) {
            changed.add("active");
        }
        return request.active();
    }

    private void recordAudit(
            UUID tenantId, UUID actorUserId, String action, UUID guideId, Map<String, Object> metadata, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "size_guide:" + guideId,
                AuditResult.SUCCESS,
                metadata,
                now,
                MDC.get("traceId")));
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw CommerceOsException.validationFailed(
                    "Page size limit is out of bounds.",
                    List.of(new FieldViolation(
                            "/limit", "Limit must be between 1 and " + MAX_PAGE_SIZE + ".", "OUT_OF_RANGE")));
        }
        return limit;
    }
}
