package com.commerceos.storefront.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.StepUpVerifier;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageRevisionView;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageSectionView;
import com.commerceos.storefront.application.MerchantThemeDtos.MerchantThemeRevisionView;
import com.commerceos.storefront.application.StorefrontPublishDtos.StorefrontPageHistoryResponse;
import com.commerceos.storefront.application.StorefrontPublishDtos.StorefrontPublishResultResponse;
import com.commerceos.storefront.application.StorefrontPublishDtos.StorefrontThemeHistoryResponse;
import com.commerceos.storefront.domain.PageSection;
import com.commerceos.storefront.domain.PageStatus;
import com.commerceos.storefront.domain.StorefrontPage;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.domain.StorefrontTheme;
import com.commerceos.storefront.domain.ThemeContrastPolicy;
import com.commerceos.storefront.domain.ThemeSettings;
import com.commerceos.storefront.domain.ThemeStatus;
import com.commerceos.storefront.internal.cache.StorefrontCacheInvalidationOutboxHandler;
import com.commerceos.storefront.internal.cache.StorefrontCacheService;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Atomic, optimistic-locked, immutable-history publishing and rollback for storefront themes and
 * pages. Never mutates {@code tenants.storefront_published}, never deletes historical snapshots,
 * always re-validates schema/contrast/media, and atomically records both audit and durable
 * {@code STOREFRONT_CONTENT_INVALIDATED} outbox events.
 */
@Service
public class StorefrontPublishService {

    private static final int MAX_HISTORY_ITEMS = 50;
    private static final int CURRENT_THEME_SCHEMA_VERSION = 1;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final StepUpVerifier stepUpVerifier;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final StorefrontJdbcRepository storefrontRepository;
    private final CatalogReadFacade catalogReadFacade;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final StorefrontCacheService cacheService;
    private final Clock clock;

    public StorefrontPublishService(
            MerchantAuthorizationGuard authorizationGuard,
            StepUpVerifier stepUpVerifier,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            StorefrontJdbcRepository storefrontRepository,
            CatalogReadFacade catalogReadFacade,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            StorefrontCacheService cacheService,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.stepUpVerifier = Objects.requireNonNull(stepUpVerifier, "stepUpVerifier must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.storefrontRepository =
                Objects.requireNonNull(storefrontRepository, "storefrontRepository must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.cacheService = Objects.requireNonNull(cacheService, "cacheService must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public StorefrontThemeHistoryResponse listThemeRevisions(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<MerchantThemeRevisionView> items =
                    storefrontRepository.listThemesByTenant(tenantId, MAX_HISTORY_ITEMS).stream()
                            .map(StorefrontPublishService::toThemeView)
                            .toList();
            return new StorefrontThemeHistoryResponse(tenantId, items);
        });
    }

    public StorefrontPageHistoryResponse listPageRevisions(AuthenticatedActor actor, UUID tenantId, String rawSlug) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        String slug = StorefrontSchemaPolicy.normalizePageSlug(rawSlug);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<MerchantPageRevisionView> items =
                    storefrontRepository.listPageRevisionsBySlug(tenantId, slug, MAX_HISTORY_ITEMS).stream()
                            .map(p -> toPageView(p, storefrontRepository.findSectionsByPageId(tenantId, p.id())))
                            .toList();
            return new StorefrontPageHistoryResponse(tenantId, slug, items);
        });
    }

    public StorefrontPublishResultResponse publishThemeDraft(
            AuthenticatedActor actor, UUID tenantId, long expectedDraftVersion) {
        AuthorizedMerchantWorkspace caller = requirePublishAuthority(actor, tenantId);
        Instant now = clock.instant();
        String traceId = MDC.get("traceId");
        return tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> executePublishTheme(tenantId, caller, expectedDraftVersion, now, traceId));
    }

    private StorefrontPublishResultResponse executePublishTheme(
            UUID tenantId, AuthorizedMerchantWorkspace caller, long expectedDraftVersion, Instant now, String traceId) {
        storefrontRepository.lockTenantThemes(tenantId);
        TenantRecord tenant = requireTenant(tenantId);
        StorefrontTheme draft = storefrontRepository
                .findDraftTheme(tenantId)
                .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.CONFLICT, "No draft theme exists to publish."));
        if (draft.version() != expectedDraftVersion) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Theme draft has changed since you loaded it; reload before publishing.");
        }
        assertThemePublishable(tenantId, draft);

        Optional<StorefrontTheme> currentPubOpt = storefrontRepository.findPublishedTheme(tenantId);
        UUID archivedPreviousId = currentPubOpt.map(StorefrontTheme::id).orElse(null);
        if (currentPubOpt.isPresent()) {
            int archived = storefrontRepository.archivePublishedTheme(
                    tenantId, archivedPreviousId, caller.merchantUserId(), now);
            if (archived != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Published theme changed concurrently; retry publishing.");
            }
        }
        int promoted = storefrontRepository.promoteDraftThemeToPublished(
                tenantId, draft.id(), expectedDraftVersion, caller.merchantUserId(), now);
        if (promoted != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Theme draft changed concurrently; reload and retry.");
        }

        long invalidationSeq = storefrontRepository.sumThemeVersions(tenantId);
        UUID eventId = recordPublishEffects(
                tenantId,
                caller.merchantUserId(),
                "THEME_PUBLISHED",
                "theme:" + draft.id(),
                StorefrontCacheService.SCOPE_THEME,
                invalidationSeq,
                draft.revision(),
                archivedPreviousId,
                now,
                traceId);
        return new StorefrontPublishResultResponse(
                tenantId,
                "THEME",
                null,
                draft.id(),
                archivedPreviousId,
                draft.revision(),
                invalidationSeq,
                now,
                eventId,
                tenant.storefrontPublished());
    }

    public StorefrontPublishResultResponse rollbackTheme(
            AuthenticatedActor actor, UUID tenantId, long expectedPublishedVersion, UUID targetThemeId) {
        AuthorizedMerchantWorkspace caller = requirePublishAuthority(actor, tenantId);
        Instant now = clock.instant();
        String traceId = MDC.get("traceId");
        return tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> executeRollbackTheme(tenantId, caller, expectedPublishedVersion, targetThemeId, now, traceId));
    }

    private StorefrontPublishResultResponse executeRollbackTheme(
            UUID tenantId,
            AuthorizedMerchantWorkspace caller,
            long expectedPublishedVersion,
            UUID targetThemeId,
            Instant now,
            String traceId) {
        storefrontRepository.lockTenantThemes(tenantId);
        TenantRecord tenant = requireTenant(tenantId);
        StorefrontTheme currentPublished = storefrontRepository
                .findPublishedTheme(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("No published theme exists to roll back."));
        if (currentPublished.version() != expectedPublishedVersion) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Published theme changed in another session; reload before rolling back.");
        }
        StorefrontTheme target = storefrontRepository
                .findThemeById(tenantId, targetThemeId)
                .orElseThrow(() -> CommerceOsException.notFound("Target theme revision not found in this workspace."));
        if (target.status() != ThemeStatus.ARCHIVED) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Only historical ARCHIVED theme revisions can be restored.");
        }
        assertThemePublishable(tenantId, target);

        int archived = storefrontRepository.archivePublishedTheme(
                tenantId, currentPublished.id(), caller.merchantUserId(), now);
        if (archived != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Published theme changed concurrently; retry rollback.");
        }
        long nextRevision = storefrontRepository.findMaxThemeRevision(tenantId) + 1L;
        UUID successorId = UUID.randomUUID();
        StorefrontTheme restored = new StorefrontTheme(
                successorId,
                tenantId,
                target.presetCode(),
                nextRevision,
                CURRENT_THEME_SCHEMA_VERSION,
                ThemeStatus.PUBLISHED,
                target.settings(),
                target.id(),
                caller.merchantUserId(),
                caller.merchantUserId(),
                now,
                1L,
                now,
                now);
        storefrontRepository.insertTheme(restored);

        long invalidationSeq = storefrontRepository.sumThemeVersions(tenantId);
        UUID eventId = recordPublishEffects(
                tenantId,
                caller.merchantUserId(),
                "THEME_ROLLED_BACK",
                "theme:" + successorId,
                StorefrontCacheService.SCOPE_THEME,
                invalidationSeq,
                nextRevision,
                currentPublished.id(),
                now,
                traceId);
        return new StorefrontPublishResultResponse(
                tenantId,
                "THEME",
                null,
                successorId,
                currentPublished.id(),
                nextRevision,
                invalidationSeq,
                now,
                eventId,
                tenant.storefrontPublished());
    }

    public StorefrontPublishResultResponse publishPageDraft(
            AuthenticatedActor actor, UUID tenantId, String rawSlug, long expectedDraftVersion) {
        AuthorizedMerchantWorkspace caller = requirePublishAuthority(actor, tenantId);
        String slug = StorefrontSchemaPolicy.normalizePageSlug(rawSlug);
        Instant now = clock.instant();
        String traceId = MDC.get("traceId");
        return tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> executePublishPage(tenantId, caller, slug, expectedDraftVersion, now, traceId));
    }

    private StorefrontPublishResultResponse executePublishPage(
            UUID tenantId,
            AuthorizedMerchantWorkspace caller,
            String slug,
            long expectedDraftVersion,
            Instant now,
            String traceId) {
        storefrontRepository.lockTenantPagesBySlug(tenantId, slug);
        TenantRecord tenant = requireTenant(tenantId);
        StorefrontPage draft = storefrontRepository
                .findDraftPageBySlug(tenantId, slug)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.CONFLICT, "No draft page exists for slug '" + slug + "'."));
        if (draft.version() != expectedDraftVersion) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Page draft has changed since you loaded it; reload before publishing.");
        }
        List<PageSection> draftSections = storefrontRepository.findSectionsByPageId(tenantId, draft.id());
        assertPagePublishable(draft, draftSections);

        Optional<StorefrontPage> currentPubOpt = storefrontRepository.findPublishedPageBySlug(tenantId, slug);
        UUID archivedPreviousId = currentPubOpt.map(StorefrontPage::id).orElse(null);
        if (currentPubOpt.isPresent()) {
            int archived = storefrontRepository.archivePublishedPage(
                    tenantId, archivedPreviousId, caller.merchantUserId(), now);
            if (archived != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Published page changed concurrently; retry publishing.");
            }
        }
        int promoted = storefrontRepository.promoteDraftPageToPublished(
                tenantId, draft.id(), expectedDraftVersion, caller.merchantUserId(), now);
        if (promoted != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Page draft changed concurrently; reload and retry.");
        }

        long invalidationSeq = storefrontRepository.sumPageVersionsBySlug(tenantId, slug);
        String scope = StorefrontCacheService.SCOPE_PAGE_PREFIX + slug;
        UUID eventId = recordPublishEffects(
                tenantId,
                caller.merchantUserId(),
                "PAGE_PUBLISHED",
                "page:" + draft.id(),
                scope,
                invalidationSeq,
                draft.version() + 1L,
                archivedPreviousId,
                now,
                traceId);
        return new StorefrontPublishResultResponse(
                tenantId,
                "PAGE",
                slug,
                draft.id(),
                archivedPreviousId,
                draft.version() + 1L,
                invalidationSeq,
                now,
                eventId,
                tenant.storefrontPublished());
    }

    public StorefrontPublishResultResponse rollbackPage(
            AuthenticatedActor actor, UUID tenantId, String rawSlug, long expectedPublishedVersion, UUID targetPageId) {
        AuthorizedMerchantWorkspace caller = requirePublishAuthority(actor, tenantId);
        String slug = StorefrontSchemaPolicy.normalizePageSlug(rawSlug);
        Instant now = clock.instant();
        String traceId = MDC.get("traceId");
        return tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> executeRollbackPage(
                        tenantId, caller, slug, expectedPublishedVersion, targetPageId, now, traceId));
    }

    private StorefrontPublishResultResponse executeRollbackPage(
            UUID tenantId,
            AuthorizedMerchantWorkspace caller,
            String slug,
            long expectedPublishedVersion,
            UUID targetPageId,
            Instant now,
            String traceId) {
        storefrontRepository.lockTenantPagesBySlug(tenantId, slug);
        TenantRecord tenant = requireTenant(tenantId);
        Optional<StorefrontPage> currentPubOpt = storefrontRepository.findPublishedPageBySlug(tenantId, slug);
        long actualPubVersion = currentPubOpt.map(StorefrontPage::version).orElse(0L);
        if (actualPubVersion != expectedPublishedVersion) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Published page changed in another session; reload before rolling back.");
        }
        StorefrontPage target = storefrontRepository
                .findPageById(tenantId, targetPageId)
                .filter(p -> p.slug().equals(slug))
                .orElseThrow(() -> CommerceOsException.notFound("Target page revision not found for this slug."));
        if (target.status() != PageStatus.ARCHIVED) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Only historical ARCHIVED page revisions can be restored.");
        }
        List<PageSection> targetSections = storefrontRepository.findSectionsByPageId(tenantId, target.id());
        assertPagePublishable(target, targetSections);

        UUID archivedPreviousId = currentPubOpt.map(StorefrontPage::id).orElse(null);
        if (currentPubOpt.isPresent()) {
            int archived = storefrontRepository.archivePublishedPage(
                    tenantId, archivedPreviousId, caller.merchantUserId(), now);
            if (archived != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Published page changed concurrently; retry rollback.");
            }
        }
        long nextVersion = storefrontRepository.findMaxPageVersionBySlug(tenantId, slug) + 1L;
        UUID successorId = UUID.randomUUID();
        StorefrontPage restored = new StorefrontPage(
                successorId,
                tenantId,
                slug,
                null,
                target.id(),
                target.title(),
                target.seo(),
                target.bodyText(),
                PageStatus.PUBLISHED,
                caller.merchantUserId(),
                caller.merchantUserId(),
                now,
                nextVersion,
                now,
                now);
        storefrontRepository.insertPage(restored);
        for (PageSection sec : targetSections) {
            storefrontRepository.insertPageSection(new PageSection(
                    UUID.randomUUID(),
                    tenantId,
                    successorId,
                    sec.type(),
                    sec.position(),
                    sec.props(),
                    sec.schemaVersion(),
                    now,
                    now));
        }

        long invalidationSeq = storefrontRepository.sumPageVersionsBySlug(tenantId, slug);
        String scope = StorefrontCacheService.SCOPE_PAGE_PREFIX + slug;
        UUID eventId = recordPublishEffects(
                tenantId,
                caller.merchantUserId(),
                "PAGE_ROLLED_BACK",
                "page:" + successorId,
                scope,
                invalidationSeq,
                nextVersion,
                archivedPreviousId,
                now,
                traceId);
        return new StorefrontPublishResultResponse(
                tenantId,
                "PAGE",
                slug,
                successorId,
                archivedPreviousId,
                nextVersion,
                invalidationSeq,
                now,
                eventId,
                tenant.storefrontPublished());
    }

    private AuthorizedMerchantWorkspace requirePublishAuthority(AuthenticatedActor actor, UUID tenantId) {
        AuthorizedMerchantWorkspace caller =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        stepUpVerifier.requireFreshStepUp(actor, AuthAudience.MERCHANT);
        return caller;
    }

    private TenantRecord requireTenant(UUID tenantId) {
        return tenantDirectory
                .findTenantById(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant not found."));
    }

    private void assertThemePublishable(UUID tenantId, StorefrontTheme theme) {
        StorefrontSchemaPolicy.normalizePresetCode(theme.presetCode());
        ThemeSettings sanitized = StorefrontSchemaPolicy.validateThemeSettings(theme.settings());
        var contrast = ThemeContrastPolicy.evaluateTheme(sanitized);
        if (!contrast.valid()) {
            throw CommerceOsException.validationFailed(
                    "Theme revision fails WCAG 2.2 AA contrast validation and cannot be published.",
                    contrast.violations());
        }
        if (sanitized.logoMediaId() != null
                && !catalogReadFacade.isPublishedTenantMedia(tenantId, sanitized.logoMediaId())) {
            throw CommerceOsException.of(
                    ApiErrorCode.VALIDATION_FAILED,
                    "Theme logo asset is no longer published in this workspace and cannot be published.");
        }
    }

    private static void assertPagePublishable(StorefrontPage page, List<PageSection> sections) {
        StorefrontSchemaPolicy.requirePlainText(page.title(), "title", 1, 160);
        StorefrontSchemaPolicy.validateSeo(page.seo());
        StorefrontSchemaPolicy.sanitizeBodyText(page.bodyText());
        for (PageSection sec : sections) {
            StorefrontSchemaPolicy.validateSectionProps(sec.type(), sec.props());
        }
        StorefrontSchemaPolicy.validateSections(sections);
    }

    private UUID recordPublishEffects(
            UUID tenantId,
            UUID actorUserId,
            String auditAction,
            String resourceRef,
            String scope,
            long invalidationSeq,
            long revisionOrVersion,
            UUID archivedPreviousId,
            Instant now,
            String traceId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                auditAction,
                resourceRef,
                AuditResult.SUCCESS,
                Map.of(
                        "scope", scope,
                        "revisionOrVersion", revisionOrVersion,
                        "invalidationSeq", invalidationSeq,
                        "previousId", archivedPreviousId == null ? "" : archivedPreviousId.toString()),
                now,
                traceId));

        UUID eventId = UUID.randomUUID();
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                eventId,
                "STOREFRONT_CONTENT",
                scope,
                invalidationSeq,
                StorefrontCacheInvalidationOutboxHandler.EVENT_TYPE,
                1,
                Map.of("scope", scope, "invalidationSeq", invalidationSeq),
                now,
                5));

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cacheService.invalidateFencedBestEffort(tenantId, scope, invalidationSeq);
                }
            });
        }
        return eventId;
    }

    private static MerchantThemeRevisionView toThemeView(StorefrontTheme theme) {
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

    private static MerchantPageRevisionView toPageView(StorefrontPage page, List<PageSection> sections) {
        List<MerchantPageSectionView> sectionViews = sections.stream()
                .map(s -> new MerchantPageSectionView(s.id(), s.type(), s.position(), s.props(), s.schemaVersion()))
                .toList();
        return new MerchantPageRevisionView(
                page.id(),
                page.slug(),
                page.revisionId(),
                page.basedOnPageId(),
                page.title(),
                page.seo(),
                page.bodyText(),
                page.status(),
                page.createdByUserId(),
                page.updatedByUserId(),
                page.publishedAt(),
                page.version(),
                page.createdAt(),
                page.updatedAt(),
                sectionViews);
    }
}
