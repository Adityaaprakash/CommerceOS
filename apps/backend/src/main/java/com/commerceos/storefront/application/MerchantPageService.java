package com.commerceos.storefront.application;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.application.MerchantPageDtos.CreateDraftPageRequest;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageDetailResponse;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageListResponse;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageRevisionView;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageSectionInput;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageSectionView;
import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageSummaryView;
import com.commerceos.storefront.application.MerchantPageDtos.SavePageDraftRequest;
import com.commerceos.storefront.domain.PageSection;
import com.commerceos.storefront.domain.PageSectionType;
import com.commerceos.storefront.domain.PageSeo;
import com.commerceos.storefront.domain.PageStatus;
import com.commerceos.storefront.domain.StorefrontPage;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Authoritative merchant storefront page draft listing, creation, editing, and structured section
 * validation service. Zero {@code DELETE} grants are required: updating an existing draft archives
 * the prior draft row and inserts the successor draft revision + sanitized sections atomically.
 * Public storefront reads and publishing (Phase 10B.5) remain strictly {@code PUBLISHED}-only.
 */
@Service
public class MerchantPageService {

    private static final List<String> ALLOWED_SECTION_TYPES =
            Arrays.stream(PageSectionType.values()).map(Enum::name).sorted().toList();
    private static final List<String> RESERVED_SLUGS =
            StorefrontSchemaPolicy.RESERVED_PAGE_SLUGS.stream().sorted().toList();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final StorefrontJdbcRepository storefrontRepository;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public MerchantPageService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            StorefrontJdbcRepository storefrontRepository,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.storefrontRepository =
                Objects.requireNonNull(storefrontRepository, "storefrontRepository must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public record SavePageDraftResult(MerchantPageRevisionView revision, boolean created) {}

    private record ValidatedPageContent(String title, PageSeo seo, String bodyText, List<PageSection> sections) {}

    public MerchantPageListResponse listPages(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Map<String, StorefrontPage> publishedBySlug = new LinkedHashMap<>();
            for (StorefrontPage page : storefrontRepository.listPublishedPages(tenantId)) {
                publishedBySlug.put(page.slug(), page);
            }
            Map<String, StorefrontPage> draftBySlug = new LinkedHashMap<>();
            for (StorefrontPage page : storefrontRepository.listDraftPages(tenantId)) {
                draftBySlug.put(page.slug(), page);
            }
            TreeSet<String> slugs = new TreeSet<>();
            slugs.addAll(publishedBySlug.keySet());
            slugs.addAll(draftBySlug.keySet());

            List<MerchantPageSummaryView> items = new ArrayList<>(slugs.size());
            for (String slug : slugs) {
                StorefrontPage pub = publishedBySlug.get(slug);
                StorefrontPage draft = draftBySlug.get(slug);
                StorefrontPage active = draft != null ? draft : pub;
                boolean changed = draft != null && hasChanges(pub, draft, tenantId);
                items.add(new MerchantPageSummaryView(
                        slug,
                        active.title(),
                        draft != null ? PageStatus.DRAFT : PageStatus.PUBLISHED,
                        pub != null,
                        draft != null,
                        changed,
                        pub != null,
                        draft == null ? 0L : draft.version(),
                        active.updatedAt()));
            }
            return new MerchantPageListResponse(tenantId, List.copyOf(items), ALLOWED_SECTION_TYPES, RESERVED_SLUGS);
        });
    }

    public MerchantPageDetailResponse getPage(AuthenticatedActor actor, UUID tenantId, String rawSlug) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        String slug = StorefrontSchemaPolicy.normalizePageSlug(rawSlug);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<StorefrontPage> pubOpt = storefrontRepository.findPublishedPageBySlug(tenantId, slug);
            Optional<StorefrontPage> draftOpt = storefrontRepository.findDraftPageBySlug(tenantId, slug);
            if (pubOpt.isEmpty() && draftOpt.isEmpty()) {
                throw CommerceOsException.notFound("Storefront page not found.");
            }
            MerchantPageRevisionView pubView = pubOpt.map(
                            p -> toView(p, storefrontRepository.findSectionsByPageId(tenantId, p.id())))
                    .orElse(null);
            MerchantPageRevisionView draftView = draftOpt.map(
                            p -> toView(p, storefrontRepository.findSectionsByPageId(tenantId, p.id())))
                    .orElse(null);
            boolean changed = draftView != null && hasViewChanges(pubView, draftView);
            return new MerchantPageDetailResponse(
                    tenantId,
                    slug,
                    pubView != null,
                    changed,
                    pubView,
                    draftView,
                    ALLOWED_SECTION_TYPES,
                    RESERVED_SLUGS);
        });
    }

    public MerchantPageRevisionView createDraftPage(
            AuthenticatedActor actor, UUID tenantId, CreateDraftPageRequest request) {
        AuthorizedMerchantWorkspace caller =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        if (request == null) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        String slug = StorefrontSchemaPolicy.requireNonReservedPageSlug(request.slug());
        Instant now = clock.instant();
        UUID pageId = UUID.randomUUID();
        ValidatedPageContent content = validateContent(
                tenantId, pageId, request.title(), request.seo(), request.bodyText(), request.sections(), now);
        String traceId = MDC.get("traceId");

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                if (storefrontRepository.findPublishedPageBySlug(tenantId, slug).isPresent()
                        || storefrontRepository
                                .findDraftPageBySlug(tenantId, slug)
                                .isPresent()) {
                    throw CommerceOsException.of(
                            ApiErrorCode.CONFLICT, "A storefront page with slug '" + slug + "' already exists.");
                }
                StorefrontPage created = new StorefrontPage(
                        pageId,
                        tenantId,
                        slug,
                        null,
                        null,
                        content.title(),
                        content.seo(),
                        content.bodyText(),
                        PageStatus.DRAFT,
                        caller.merchantUserId(),
                        caller.merchantUserId(),
                        null,
                        1L,
                        now,
                        now);
                storefrontRepository.insertPage(created);
                for (PageSection section : content.sections()) {
                    storefrontRepository.insertPageSection(section);
                }
                emitPageAudit(
                        tenantId,
                        caller.merchantUserId(),
                        pageId,
                        slug,
                        true,
                        content.sections().size(),
                        now,
                        traceId);
                return toView(created, content.sections());
            });
        } catch (DuplicateKeyException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "A storefront draft page with slug '" + slug + "' already exists.");
        }
    }

    public SavePageDraftResult savePageDraft(
            AuthenticatedActor actor,
            UUID tenantId,
            String rawSlug,
            long expectedVersion,
            SavePageDraftRequest request) {
        AuthorizedMerchantWorkspace caller =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        if (request == null) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        String slug = StorefrontSchemaPolicy.normalizePageSlug(rawSlug);
        Instant now = clock.instant();
        UUID nextPageId = UUID.randomUUID();
        ValidatedPageContent content = validateContent(
                tenantId, nextPageId, request.title(), request.seo(), request.bodyText(), request.sections(), now);
        String traceId = MDC.get("traceId");

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                Optional<StorefrontPage> pubOpt = storefrontRepository.findPublishedPageBySlug(tenantId, slug);
                Optional<StorefrontPage> draftOpt = storefrontRepository.findDraftPageBySlug(tenantId, slug);
                if (pubOpt.isEmpty() && draftOpt.isEmpty()) {
                    throw CommerceOsException.notFound("Storefront page not found; create a new draft page first.");
                }

                if (draftOpt.isEmpty()) {
                    if (expectedVersion != 0L) {
                        throw CommerceOsException.of(
                                ApiErrorCode.PRECONDITION_FAILED,
                                "No active draft exists for this page; use If-Match: \"0\" to create one.");
                    }
                    StorefrontPage created = new StorefrontPage(
                            nextPageId,
                            tenantId,
                            slug,
                            null,
                            pubOpt.get().id(),
                            content.title(),
                            content.seo(),
                            content.bodyText(),
                            PageStatus.DRAFT,
                            caller.merchantUserId(),
                            caller.merchantUserId(),
                            null,
                            1L,
                            now,
                            now);
                    storefrontRepository.insertPage(created);
                    for (PageSection section : content.sections()) {
                        storefrontRepository.insertPageSection(section);
                    }
                    emitPageAudit(
                            tenantId,
                            caller.merchantUserId(),
                            nextPageId,
                            slug,
                            true,
                            content.sections().size(),
                            now,
                            traceId);
                    return new SavePageDraftResult(toView(created, content.sections()), true);
                }

                StorefrontPage existing = draftOpt.get();
                if (expectedVersion == 0L) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED,
                            "A draft already exists for this page; reload and supply its current If-Match version.");
                }
                int archived = storefrontRepository.archiveDraftPageWithVersion(
                        tenantId, slug, expectedVersion, caller.merchantUserId(), now);
                if (archived != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED,
                            "Page draft was modified by another session; reload before saving.");
                }
                StorefrontPage updated = new StorefrontPage(
                        nextPageId,
                        tenantId,
                        slug,
                        null,
                        existing.basedOnPageId(),
                        content.title(),
                        content.seo(),
                        content.bodyText(),
                        PageStatus.DRAFT,
                        existing.createdByUserId(),
                        caller.merchantUserId(),
                        null,
                        existing.version() + 1L,
                        existing.createdAt(),
                        now);
                storefrontRepository.insertPage(updated);
                for (PageSection section : content.sections()) {
                    storefrontRepository.insertPageSection(section);
                }
                emitPageAudit(
                        tenantId,
                        caller.merchantUserId(),
                        nextPageId,
                        slug,
                        false,
                        content.sections().size(),
                        now,
                        traceId);
                return new SavePageDraftResult(toView(updated, content.sections()), false);
            });
        } catch (DuplicateKeyException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Page draft was modified concurrently by another session; reload before saving.");
        }
    }

    private ValidatedPageContent validateContent(
            UUID tenantId,
            UUID pageId,
            String rawTitle,
            PageSeo rawSeo,
            String rawBodyText,
            List<MerchantPageSectionInput> rawSections,
            Instant now) {
        String title = StorefrontSchemaPolicy.requirePlainText(rawTitle, "title", 1, 160);
        PageSeo seo = StorefrontSchemaPolicy.validateSeo(rawSeo);
        String bodyText = rawBodyText == null ? null : StorefrontSchemaPolicy.sanitizeBodyText(rawBodyText);
        if (bodyText != null && bodyText.isEmpty()) {
            bodyText = null;
        }
        List<MerchantPageSectionInput> sectionInputs = rawSections == null ? List.of() : rawSections;
        if (sectionInputs.size() > StorefrontSchemaPolicy.MAX_SECTIONS_PER_PAGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.VALIDATION_FAILED,
                    "Page sections exceed maximum of " + StorefrontSchemaPolicy.MAX_SECTIONS_PER_PAGE);
        }
        List<PageSection> sections = new ArrayList<>(sectionInputs.size());
        for (int i = 0; i < sectionInputs.size(); i++) {
            MerchantPageSectionInput input = sectionInputs.get(i);
            if (input == null || input.type() == null || input.props() == null) {
                throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Section type and props are required.");
            }
            int schemaVersion = input.schemaVersion() == null ? 1 : input.schemaVersion();
            if (schemaVersion < 1) {
                throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Section schemaVersion must be >= 1.");
            }
            Map<String, Object> sanitizedProps =
                    StorefrontSchemaPolicy.validateSectionProps(input.type(), input.props());
            sections.add(new PageSection(
                    UUID.randomUUID(), tenantId, pageId, input.type(), i, sanitizedProps, schemaVersion, now, now));
        }
        StorefrontSchemaPolicy.validateSections(sections);
        return new ValidatedPageContent(title, seo, bodyText, List.copyOf(sections));
    }

    private boolean hasChanges(StorefrontPage pub, StorefrontPage draft, UUID tenantId) {
        if (pub == null) {
            return true;
        }
        if (!Objects.equals(pub.title(), draft.title())
                || !Objects.equals(pub.seo(), draft.seo())
                || !Objects.equals(pub.bodyText(), draft.bodyText())) {
            return true;
        }
        List<PageSection> pubSections = storefrontRepository.findSectionsByPageId(tenantId, pub.id());
        List<PageSection> draftSections = storefrontRepository.findSectionsByPageId(tenantId, draft.id());
        if (pubSections.size() != draftSections.size()) {
            return true;
        }
        for (int i = 0; i < pubSections.size(); i++) {
            PageSection a = pubSections.get(i);
            PageSection b = draftSections.get(i);
            if (a.type() != b.type()
                    || a.position() != b.position()
                    || a.schemaVersion() != b.schemaVersion()
                    || !Objects.equals(a.props(), b.props())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasViewChanges(MerchantPageRevisionView pub, MerchantPageRevisionView draft) {
        if (pub == null) {
            return true;
        }
        if (!Objects.equals(pub.title(), draft.title())
                || !Objects.equals(pub.seo(), draft.seo())
                || !Objects.equals(pub.bodyText(), draft.bodyText())) {
            return true;
        }
        if (pub.sections().size() != draft.sections().size()) {
            return true;
        }
        for (int i = 0; i < pub.sections().size(); i++) {
            MerchantPageSectionView a = pub.sections().get(i);
            MerchantPageSectionView b = draft.sections().get(i);
            if (a.type() != b.type()
                    || a.position() != b.position()
                    || a.schemaVersion() != b.schemaVersion()
                    || !Objects.equals(a.props(), b.props())) {
                return true;
            }
        }
        return false;
    }

    private void emitPageAudit(
            UUID tenantId,
            UUID actorUserId,
            UUID pageId,
            String slug,
            boolean created,
            int sectionCount,
            Instant now,
            String traceId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                created ? "PAGE_DRAFT_CREATED" : "PAGE_DRAFT_UPDATED",
                "page:" + pageId,
                AuditResult.SUCCESS,
                Map.of("slug", slug, "sectionCount", sectionCount),
                now,
                traceId));
    }

    private static MerchantPageRevisionView toView(StorefrontPage page, List<PageSection> sections) {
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
