package com.commerceos.storefront.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.PublishedMediaAssetSummary;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.application.MerchantThemeDtos.MerchantThemeRevisionView;
import com.commerceos.storefront.application.MerchantThemeDtos.MerchantThemeStateResponse;
import com.commerceos.storefront.application.MerchantThemeDtos.SaveThemeDraftRequest;
import com.commerceos.storefront.application.MerchantThemeDtos.ThemeDraftValidationResponse;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.domain.StorefrontTheme;
import com.commerceos.storefront.domain.ThemeContrastPolicy;
import com.commerceos.storefront.domain.ThemeContrastPolicy.ContrastEvaluation;
import com.commerceos.storefront.domain.ThemeSettings;
import com.commerceos.storefront.domain.ThemeStatus;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Authoritative merchant theme state, constrained draft editing, WCAG 2.2 AA contrast validation,
 * and optimistic concurrency service. Publishing and rollback are deferred to Phase 10B.5.
 */
@Service
public class MerchantThemeService {

    private static final int CURRENT_THEME_SCHEMA_VERSION = 1;
    private static final int MAX_PICKER_MEDIA_ITEMS = 50;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final StorefrontJdbcRepository storefrontRepository;
    private final CatalogReadFacade catalogReadFacade;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public MerchantThemeService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            StorefrontJdbcRepository storefrontRepository,
            CatalogReadFacade catalogReadFacade,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.storefrontRepository =
                Objects.requireNonNull(storefrontRepository, "storefrontRepository must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public record SaveDraftResult(MerchantThemeRevisionView revision, boolean created) {}

    public MerchantThemeStateResponse getThemeState(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            StorefrontTheme published = storefrontRepository
                    .findPublishedTheme(tenantId)
                    .orElseThrow(() ->
                            CommerceOsException.of(ApiErrorCode.NOT_FOUND, "Published storefront theme not found."));
            Optional<StorefrontTheme> draftOpt = storefrontRepository.findDraftTheme(tenantId);
            StorefrontTheme activeForChecks = draftOpt.orElse(published);
            ContrastEvaluation contrast = ThemeContrastPolicy.evaluateTheme(activeForChecks.settings());
            boolean hasChanges = draftOpt.isPresent()
                    && (!draftOpt.get().presetCode().equals(published.presetCode())
                            || !draftOpt.get().settings().equals(published.settings()));

            return new MerchantThemeStateResponse(
                    tenantId,
                    toView(published),
                    draftOpt.map(MerchantThemeService::toView).orElse(null),
                    hasChanges,
                    contrast.resolvedAccentInkHex(),
                    contrast.checks(),
                    StorefrontSchemaPolicy.ALLOWED_PRESET_CODES.stream()
                            .sorted()
                            .toList(),
                    StorefrontSchemaPolicy.ALLOWED_FONT_PRESETS.stream()
                            .sorted()
                            .toList(),
                    StorefrontSchemaPolicy.ALLOWED_LAYOUT_PRESETS.stream()
                            .sorted()
                            .toList());
        });
    }

    public MerchantThemeRevisionView getThemeDraft(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> storefrontRepository
                        .findDraftTheme(tenantId)
                        .map(MerchantThemeService::toView)
                        .orElseThrow(() -> CommerceOsException.notFound("No draft theme revision currently exists.")));
    }

    public ThemeDraftValidationResponse validateDraft(
            AuthenticatedActor actor, UUID tenantId, SaveThemeDraftRequest request) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        if (request == null) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        String presetCode = StorefrontSchemaPolicy.normalizePresetCode(request.presetCode());
        ThemeSettings sanitized = StorefrontSchemaPolicy.validateThemeSettings(request.settings());
        ContrastEvaluation contrast = ThemeContrastPolicy.evaluateTheme(sanitized);
        List<FieldViolation> violations = new ArrayList<>(contrast.violations());
        if (sanitized.logoMediaId() != null
                && !catalogReadFacade.isPublishedTenantMedia(tenantId, sanitized.logoMediaId())) {
            violations.add(new FieldViolation(
                    "/settings/logoMediaId",
                    "Referenced media asset does not exist or is not published in this workspace.",
                    "INVALID_MEDIA_REFERENCE"));
        }
        // Explicitly keep presetCode referenced to ensure normalization ran.
        if (presetCode.isBlank()) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "presetCode must not be blank.");
        }
        return new ThemeDraftValidationResponse(
                violations.isEmpty(), contrast.resolvedAccentInkHex(), contrast.checks(), List.copyOf(violations));
    }

    public SaveDraftResult saveDraft(
            AuthenticatedActor actor, UUID tenantId, long expectedVersion, SaveThemeDraftRequest request) {
        AuthorizedMerchantWorkspace caller =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        if (request == null) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        String presetCode = StorefrontSchemaPolicy.normalizePresetCode(request.presetCode());
        ThemeSettings sanitized = StorefrontSchemaPolicy.validateThemeSettings(request.settings());
        ContrastEvaluation contrast = ThemeContrastPolicy.evaluateTheme(sanitized);
        List<FieldViolation> violations = new ArrayList<>(contrast.violations());
        if (sanitized.logoMediaId() != null
                && !catalogReadFacade.isPublishedTenantMedia(tenantId, sanitized.logoMediaId())) {
            violations.add(new FieldViolation(
                    "/settings/logoMediaId",
                    "Referenced media asset does not exist or is not published in this workspace.",
                    "INVALID_MEDIA_REFERENCE"));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "Theme draft failed schema, media, or WCAG 2.2 AA contrast validation.", violations);
        }

        Instant now = clock.instant();
        String traceId = MDC.get("traceId");
        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                StorefrontTheme published = storefrontRepository
                        .findPublishedTheme(tenantId)
                        .orElseThrow(() -> CommerceOsException.of(
                                ApiErrorCode.NOT_FOUND, "Published storefront theme not found."));
                Optional<StorefrontTheme> existingDraftOpt = storefrontRepository.findDraftTheme(tenantId);

                if (existingDraftOpt.isEmpty()) {
                    if (expectedVersion != 0L) {
                        throw CommerceOsException.of(
                                ApiErrorCode.PRECONDITION_FAILED,
                                "No draft exists to update; use If-Match: \"0\" to create a new draft.");
                    }
                    long nextRevision = storefrontRepository.findMaxThemeRevision(tenantId) + 1L;
                    UUID draftId = UUID.randomUUID();
                    StorefrontTheme created = new StorefrontTheme(
                            draftId,
                            tenantId,
                            presetCode,
                            nextRevision,
                            CURRENT_THEME_SCHEMA_VERSION,
                            ThemeStatus.DRAFT,
                            sanitized,
                            published.id(),
                            caller.merchantUserId(),
                            caller.merchantUserId(),
                            null,
                            1L,
                            now,
                            now);
                    storefrontRepository.insertTheme(created);
                    emitDraftAudit(
                            tenantId, caller.merchantUserId(), draftId, nextRevision, presetCode, true, now, traceId);
                    return new SaveDraftResult(toView(created), true);
                }

                StorefrontTheme existing = existingDraftOpt.get();
                if (expectedVersion == 0L) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED,
                            "A draft revision already exists; reload and supply its current If-Match version.");
                }
                int updated = storefrontRepository.updateDraftThemeWithVersion(
                        tenantId,
                        existing.id(),
                        presetCode,
                        CURRENT_THEME_SCHEMA_VERSION,
                        sanitized,
                        caller.merchantUserId(),
                        expectedVersion,
                        now);
                if (updated != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED,
                            "Theme draft was modified by another session; reload before saving.");
                }
                StorefrontTheme refreshed = new StorefrontTheme(
                        existing.id(),
                        tenantId,
                        presetCode,
                        existing.revision(),
                        CURRENT_THEME_SCHEMA_VERSION,
                        ThemeStatus.DRAFT,
                        sanitized,
                        existing.basedOnThemeId(),
                        existing.createdByUserId(),
                        caller.merchantUserId(),
                        null,
                        existing.version() + 1L,
                        existing.createdAt(),
                        now);
                emitDraftAudit(
                        tenantId,
                        caller.merchantUserId(),
                        existing.id(),
                        existing.revision(),
                        presetCode,
                        false,
                        now,
                        traceId);
                return new SaveDraftResult(toView(refreshed), false);
            });
        } catch (DuplicateKeyException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Theme draft was created concurrently by another session; reload before saving.");
        }
    }

    public List<PublishedMediaAssetSummary> listPublishedMedia(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        return catalogReadFacade.listPublishedTenantMedia(tenantId, MAX_PICKER_MEDIA_ITEMS);
    }

    private void emitDraftAudit(
            UUID tenantId,
            UUID actorUserId,
            UUID draftId,
            long revision,
            String presetCode,
            boolean created,
            Instant now,
            String traceId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                created ? "THEME_DRAFT_CREATED" : "THEME_DRAFT_UPDATED",
                "theme:" + draftId,
                AuditResult.SUCCESS,
                Map.of("revision", revision, "presetCode", presetCode, "schemaVersion", CURRENT_THEME_SCHEMA_VERSION),
                now,
                traceId));
    }

    private static MerchantThemeRevisionView toView(StorefrontTheme theme) {
        return new MerchantThemeRevisionView(
                theme.id(),
                theme.presetCode(),
                theme.revision(),
                theme.schemaVersion(),
                theme.status(),
                theme.settings(),
                theme.basedOnThemeId(),
                theme.createdByUserId(),
                theme.updatedByUserId(),
                theme.publishedAt(),
                theme.version(),
                theme.createdAt(),
                theme.updatedAt());
    }
}
