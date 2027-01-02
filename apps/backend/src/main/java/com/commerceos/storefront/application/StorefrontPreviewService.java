package com.commerceos.storefront.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.PublicCatalogModels.CatalogSortMode;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCategoryRef;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionSummary;
import com.commerceos.catalog.application.PublicCatalogModels.PublicFilterableAttribute;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductCard;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductQuery;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontConfigResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontMerchantInfo;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontPageResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontSectionResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontThemeResponse;
import com.commerceos.storefront.application.StorefrontPreviewDtos.IssuePreviewTokenRequest;
import com.commerceos.storefront.application.StorefrontPreviewDtos.IssuedPreviewTokenResponse;
import com.commerceos.storefront.application.StorefrontPreviewDtos.PreviewTarget;
import com.commerceos.storefront.application.StorefrontPreviewDtos.StorefrontPreviewSnapshotResponse;
import com.commerceos.storefront.application.StorefrontPreviewTokenService.PreviewTokenClaims;
import com.commerceos.storefront.domain.PageSection;
import com.commerceos.storefront.domain.PageStatus;
import com.commerceos.storefront.domain.StorefrontPage;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.domain.StorefrontTheme;
import com.commerceos.storefront.domain.ThemeContrastPolicy;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import com.commerceos.tenancy.application.HostnameNormalizer;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.SignedHostVerificationService;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import com.commerceos.tenancy.application.TenantModels.TenantDomainRecord;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.WorkspacePermission;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Issues and verifies cryptographically signed, tenant-bound, revision-bound draft preview tokens.
 * Never mutates {@code storefront_published}, never grants shopper/merchant sessions, and fails
 * closed on tampered, expired, cross-tenant, wrong-purpose, or superseded draft references.
 */
@Service
public class StorefrontPreviewService {

    public static final String HEADER_PREVIEW_TOKEN = "X-Preview-Token";
    public static final String RESOLVE_URI_PATH = "/api/v1/storefront-preview/resolve";

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantDirectory tenantDirectory;
    private final SignedHostVerificationService signedHostVerificationService;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final StorefrontJdbcRepository storefrontRepository;
    private final CatalogReadFacade catalogReadFacade;
    private final StorefrontPreviewTokenService tokenService;
    private final UsageQuotaPort usageQuotaPort;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public StorefrontPreviewService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantDirectory tenantDirectory,
            SignedHostVerificationService signedHostVerificationService,
            TenantTransactionExecutor tenantTxExecutor,
            StorefrontJdbcRepository storefrontRepository,
            CatalogReadFacade catalogReadFacade,
            StorefrontPreviewTokenService tokenService,
            UsageQuotaPort usageQuotaPort,
            AuditRecorder auditRecorder,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.signedHostVerificationService =
                Objects.requireNonNull(signedHostVerificationService, "signedHostVerificationService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.storefrontRepository =
                Objects.requireNonNull(storefrontRepository, "storefrontRepository must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.tokenService = Objects.requireNonNull(tokenService, "tokenService must not be null");
        this.usageQuotaPort = Objects.requireNonNull(usageQuotaPort, "usageQuotaPort must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public IssuedPreviewTokenResponse issuePreviewToken(
            AuthenticatedActor actor, UUID tenantId, IssuePreviewTokenRequest request) {
        AuthorizedMerchantWorkspace caller =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.THEME_PUBLISH);
        PreviewTarget target = (request == null || request.target() == null) ? PreviewTarget.THEME : request.target();
        String requestedSlug = resolveRequestedSlug(request, target);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(tokenService.tokenTtl());
        String traceId = MDC.get("traceId");

        return tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> buildIssuedPreview(tenantId, caller, target, requestedSlug, now, expiresAt, traceId));
    }

    private IssuedPreviewTokenResponse buildIssuedPreview(
            UUID tenantId,
            AuthorizedMerchantWorkspace caller,
            PreviewTarget target,
            String requestedSlug,
            Instant now,
            Instant expiresAt,
            String traceId) {
        TenantRecord tenant = tenantDirectory
                .findTenantById(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant not found."));
        assertTenantPreviewEligible(tenant);
        TenantDomainRecord primaryDomain = tenantDirectory
                .findPrimaryVerifiedDomain(tenantId)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.CONFLICT, "Tenant has no verified primary storefront domain."));
        String host = primaryDomain.normalizedHost().trim().toLowerCase(Locale.ROOT);

        StorefrontTheme theme = storefrontRepository
                .findDraftTheme(tenantId)
                .or(() -> storefrontRepository.findPublishedTheme(tenantId))
                .orElseThrow(() -> CommerceOsException.notFound("No storefront theme available to preview."));
        assertThemeSafeForPreview(tenantId, theme);

        StorefrontPage boundPage = resolveBoundPageForIssue(tenantId, requestedSlug);
        UUID previewId = UUID.randomUUID();
        PreviewTokenClaims claims = new PreviewTokenClaims(
                StorefrontPreviewTokenService.PURPOSE,
                previewId,
                tenantId,
                host,
                target,
                theme.id(),
                theme.version(),
                theme.status(),
                pageSlugOf(boundPage),
                pageIdOf(boundPage),
                pageStatusOf(boundPage),
                now.getEpochSecond(),
                expiresAt.getEpochSecond());
        String token = tokenService.sign(claims);
        String previewUrl = tokenService.buildPreviewUrl(host, token);
        recordIssueAudit(tenantId, caller.merchantUserId(), previewId, target, theme, boundPage, now, traceId);

        return new IssuedPreviewTokenResponse(
                previewId,
                tenantId,
                host,
                previewUrl,
                token,
                expiresAt,
                StorefrontPreviewTokenService.REPLAY_POLICY,
                target,
                theme.id(),
                theme.version(),
                theme.status(),
                pageSlugOf(boundPage),
                pageIdOf(boundPage),
                pageStatusOf(boundPage));
    }

    public StorefrontPreviewSnapshotResponse resolvePreview(HttpServletRequest httpRequest, String rawHeaderToken) {
        if (httpRequest.getHeader("X-Tenant-Id") != null) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Preview requests must not supply client X-Tenant-Id headers.");
        }
        PreviewTokenClaims claims = tokenService.verify(rawHeaderToken);
        String verifiedIngressHost = verifyIngressHostBinding(httpRequest, claims.host());
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                claims.tenantId(), () -> assemblePreviewSnapshot(claims, verifiedIngressHost));
    }

    private StorefrontPreviewSnapshotResponse assemblePreviewSnapshot(
            PreviewTokenClaims claims, String verifiedIngressHost) {
        UUID tenantId = claims.tenantId();
        TenantRecord tenant = tenantDirectory
                .findTenantById(tenantId)
                .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.FORBIDDEN, "Preview tenant unavailable."));
        assertTenantPreviewEligible(tenant);

        TenantDomainRecord primaryDomain = tenantDirectory
                .findPrimaryVerifiedDomain(tenantId)
                .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.FORBIDDEN, "Preview host unavailable."));
        if (!primaryDomain.normalizedHost().equalsIgnoreCase(claims.host())) {
            throw CommerceOsException.of(ApiErrorCode.FORBIDDEN, "Preview token host does not match tenant domain.");
        }

        StorefrontTheme theme = loadVerifiedThemeForPreview(tenantId, claims);
        StorefrontPage boundPage = loadVerifiedPageForPreview(tenantId, claims);
        StorefrontPage homePageEntity = (boundPage != null && "home".equals(boundPage.slug()))
                ? boundPage
                : storefrontRepository.findPublishedPageBySlug(tenantId, "home").orElse(null);

        StorefrontConfigResponse config = buildPreviewConfig(tenantId, theme);
        List<PublicCollectionSummary> collections =
                catalogReadFacade.listPublicCollections(tenantId, null, 12).items();
        List<PublicProductCard> products = catalogReadFacade
                .searchPublicProducts(
                        tenantId,
                        new PublicProductQuery(
                                null, null, null, null, null, null, CatalogSortMode.NEWEST, null, 12, null, null))
                .items();

        return new StorefrontPreviewSnapshotResponse(
                claims.previewId(),
                tenantId,
                verifiedIngressHost,
                tenant.storefrontPublished(),
                claims.target(),
                theme.id(),
                theme.version(),
                theme.revision(),
                theme.status(),
                pageSlugOf(boundPage),
                pageIdOf(boundPage),
                pageStatusOf(boundPage),
                StorefrontPreviewTokenService.toExpiresAt(claims.exp()),
                StorefrontPreviewTokenService.REPLAY_POLICY,
                config,
                homePageEntity == null ? null : toPageResponse(tenantId, homePageEntity),
                boundPage == null ? null : toPageResponse(tenantId, boundPage),
                collections,
                products);
    }

    private StorefrontTheme loadVerifiedThemeForPreview(UUID tenantId, PreviewTokenClaims claims) {
        StorefrontTheme theme = storefrontRepository
                .findThemeById(tenantId, claims.themeRevisionId())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.CONFLICT, "Previewed theme revision no longer exists; regenerate preview."));
        if (theme.status() != claims.themeKind() || theme.version() != claims.themeVersion()) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Theme draft has changed since this preview link was issued; regenerate preview.");
        }
        assertThemeSafeForPreview(tenantId, theme);
        return theme;
    }

    private StorefrontPage loadVerifiedPageForPreview(UUID tenantId, PreviewTokenClaims claims) {
        if (claims.pageId() == null) {
            return null;
        }
        StorefrontPage boundPage = storefrontRepository
                .findPageById(tenantId, claims.pageId())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.CONFLICT, "Previewed page revision no longer exists; regenerate preview."));
        if (boundPage.status() != claims.pageKind() || !boundPage.slug().equals(claims.pageSlug())) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Page draft has been superseded since this preview link was issued; regenerate preview.");
        }
        return boundPage;
    }

    private StorefrontConfigResponse buildPreviewConfig(UUID tenantId, StorefrontTheme theme) {
        PublicTenantProfile profile = tenantDirectory
                .findPublicTenantProfile(tenantId)
                .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.NOT_FOUND, "Tenant profile not found."));
        List<String> publishedPageSlugs = storefrontRepository.listPublishedPageSlugsExcluding(tenantId, "home");
        List<PublicCategoryRef> categories = catalogReadFacade.listVisibleCategories(tenantId);
        List<PublicFilterableAttribute> filters = catalogReadFacade.listFilterableAttributes(tenantId);
        boolean showPlatformBadge = !usageQuotaPort.canRemovePlatformBadge(tenantId);
        return new StorefrontConfigResponse(
                new StorefrontMerchantInfo(
                        profile.slug(),
                        profile.displayName(),
                        profile.legalName(),
                        profile.supportEmail(),
                        profile.supportPhone(),
                        profile.grievanceOfficerName(),
                        profile.grievanceOfficerContact()),
                new StorefrontThemeResponse(
                        theme.id(), theme.presetCode(), theme.revision(), theme.settings(), theme.publishedAt()),
                publishedPageSlugs,
                categories,
                filters,
                showPlatformBadge);
    }

    private static String resolveRequestedSlug(IssuePreviewTokenRequest request, PreviewTarget target) {
        if (request == null || request.pageSlug() == null || request.pageSlug().isBlank()) {
            return target == PreviewTarget.PAGE ? "home" : null;
        }
        return StorefrontSchemaPolicy.normalizePageSlug(request.pageSlug());
    }

    private StorefrontPage resolveBoundPageForIssue(UUID tenantId, String requestedSlug) {
        if (requestedSlug == null) {
            return null;
        }
        return storefrontRepository
                .findDraftPageBySlug(tenantId, requestedSlug)
                .or(() -> storefrontRepository.findPublishedPageBySlug(tenantId, requestedSlug))
                .orElseThrow(() -> CommerceOsException.notFound(
                        "No saved draft or published page found for slug '" + requestedSlug + "'."));
    }

    private void recordIssueAudit(
            UUID tenantId,
            UUID userId,
            UUID previewId,
            PreviewTarget target,
            StorefrontTheme theme,
            StorefrontPage boundPage,
            Instant now,
            String traceId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                userId.toString(),
                ActorType.MERCHANT_USER,
                null,
                "STOREFRONT_PREVIEW_TOKEN_ISSUED",
                "preview:" + previewId,
                AuditResult.SUCCESS,
                Map.of(
                        "target", target.name(),
                        "themeRevisionId", theme.id().toString(),
                        "themeKind", theme.status().name(),
                        "pageSlug", boundPage == null ? "" : boundPage.slug()),
                now,
                traceId));
    }

    private String verifyIngressHostBinding(HttpServletRequest request, String tokenHost) {
        String rawHost = request.getHeader("X-Internal-Tenant-Host");
        String rawTs = request.getHeader("X-Internal-Tenant-Timestamp");
        String rawSig = request.getHeader("X-Internal-Tenant-Signature");
        if (!signedHostVerificationService.verify("POST", RESOLVE_URI_PATH, rawHost, rawTs, rawSig)) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Signed internal storefront host header is invalid.");
        }
        String normalized =
                HostnameNormalizer.normalizeRequestHostHeader(rawHost).host();
        if (!normalized.equalsIgnoreCase(tokenHost)) {
            throw CommerceOsException.of(
                    ApiErrorCode.FORBIDDEN, "Preview token is not valid for this storefront host.");
        }
        return normalized;
    }

    private static void assertTenantPreviewEligible(TenantRecord tenant) {
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(ApiErrorCode.FORBIDDEN, "Tenant is not eligible for preview.");
        }
    }

    private void assertThemeSafeForPreview(UUID tenantId, StorefrontTheme theme) {
        StorefrontSchemaPolicy.normalizePresetCode(theme.presetCode());
        var sanitized = StorefrontSchemaPolicy.validateThemeSettings(theme.settings());
        var contrast = ThemeContrastPolicy.evaluateTheme(sanitized);
        if (!contrast.valid()) {
            throw CommerceOsException.validationFailed(
                    "Theme draft fails WCAG 2.2 AA contrast validation.", contrast.violations());
        }
        if (sanitized.logoMediaId() != null
                && !catalogReadFacade.isPublishedTenantMedia(tenantId, sanitized.logoMediaId())) {
            throw CommerceOsException.of(
                    ApiErrorCode.VALIDATION_FAILED, "Theme logo asset is no longer published in this workspace.");
        }
    }

    private StorefrontPageResponse toPageResponse(UUID tenantId, StorefrontPage page) {
        StorefrontSchemaPolicy.validateSeo(page.seo());
        StorefrontSchemaPolicy.sanitizeBodyText(page.bodyText());
        List<PageSection> sections = storefrontRepository.findSectionsByPageId(tenantId, page.id());
        StorefrontSchemaPolicy.validateSections(sections);
        List<StorefrontSectionResponse> sectionDtos = sections.stream()
                .map(s -> new StorefrontSectionResponse(s.id(), s.type(), s.position(), s.props(), s.schemaVersion()))
                .toList();
        return new StorefrontPageResponse(
                page.id(), page.slug(), page.title(), page.seo(), page.bodyText(), page.publishedAt(), sectionDtos);
    }

    private static String pageSlugOf(StorefrontPage page) {
        return page == null ? null : page.slug();
    }

    private static UUID pageIdOf(StorefrontPage page) {
        return page == null ? null : page.id();
    }

    private static PageStatus pageStatusOf(StorefrontPage page) {
        return page == null ? null : page.status();
    }
}
