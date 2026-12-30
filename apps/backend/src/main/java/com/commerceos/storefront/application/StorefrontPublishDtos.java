package com.commerceos.storefront.application;

import com.commerceos.storefront.application.MerchantPageDtos.MerchantPageRevisionView;
import com.commerceos.storefront.application.MerchantThemeDtos.MerchantThemeRevisionView;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Merchant-authenticated storefront publishing, immutable revision history, and rollback contracts
 * for Phase 10B.5.
 */
public final class StorefrontPublishDtos {

    private StorefrontPublishDtos() {}

    public record RollbackThemeRequest(@NotNull UUID targetThemeId) {}

    public record RollbackPageRequest(@NotNull UUID targetPageId) {}

    public record StorefrontThemeHistoryResponse(UUID tenantId, List<MerchantThemeRevisionView> items) {}

    public record StorefrontPageHistoryResponse(UUID tenantId, String slug, List<MerchantPageRevisionView> items) {}

    public record StorefrontPublishResultResponse(
            UUID tenantId,
            String target,
            String pageSlug,
            UUID publishedRevisionId,
            UUID archivedPreviousId,
            long revisionOrVersion,
            long invalidationSeq,
            Instant publishedAt,
            UUID invalidationEventId,
            boolean storefrontPublished) {}
}
