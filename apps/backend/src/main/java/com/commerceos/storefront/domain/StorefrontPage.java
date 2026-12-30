package com.commerceos.storefront.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record StorefrontPage(
        UUID id,
        UUID tenantId,
        String slug,
        UUID revisionId,
        UUID basedOnPageId,
        String title,
        PageSeo seo,
        String bodyText,
        PageStatus status,
        UUID createdByUserId,
        UUID updatedByUserId,
        Instant publishedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public StorefrontPage {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(slug, "slug must not be null");
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(seo, "seo must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public StorefrontPage(
            UUID id,
            UUID tenantId,
            String slug,
            UUID revisionId,
            String title,
            PageSeo seo,
            String bodyText,
            PageStatus status,
            Instant publishedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {
        this(
                id,
                tenantId,
                slug,
                revisionId,
                null,
                title,
                seo,
                bodyText,
                status,
                null,
                null,
                publishedAt,
                version,
                createdAt,
                updatedAt);
    }
}
