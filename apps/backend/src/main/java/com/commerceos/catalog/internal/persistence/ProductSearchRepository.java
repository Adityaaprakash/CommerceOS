package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.domain.ProductImageStatus;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedTypedCursor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC query and full-text index engine for {@code products.search_vector} maintenance,
 * {@code pg_trgm} autocomplete, variant-aware public filtering, price projections,
 * sorted keyset pagination, and safe public media projection.
 */
@Repository
public class ProductSearchRepository {

    private static final String REFRESH_VECTOR_EXPR = """
            setweight(to_tsvector('simple', coalesce(p.title, '')), 'A')
            || setweight(
                to_tsvector(
                    'simple',
                    coalesce((
                        SELECT string_agg(pv.sku, ' ')
                        FROM public.product_variants pv
                        WHERE pv.tenant_id = p.tenant_id
                          AND pv.product_id = p.id
                          AND pv.active = true
                    ), '')
                ),
                'A'
            )
            || setweight(
                to_tsvector(
                    'simple',
                    coalesce((
                        SELECT string_agg(c.title, ' ')
                        FROM public.product_categories pc
                        JOIN public.categories c
                          ON c.tenant_id = pc.tenant_id
                         AND c.id = pc.category_id
                        WHERE pc.tenant_id = p.tenant_id
                          AND pc.product_id = p.id
                    ), '')
                ),
                'B'
            )
            || setweight(
                to_tsvector(
                    'simple',
                    coalesce((
                        SELECT string_agg(a.label || ' ' || av.label, ' ')
                        FROM public.product_attribute_values pav
                        JOIN public.attributes a
                          ON a.tenant_id = pav.tenant_id
                         AND a.id = pav.attribute_id
                        JOIN public.attribute_values av
                          ON av.tenant_id = pav.tenant_id
                         AND av.attribute_id = pav.attribute_id
                         AND av.id = pav.attribute_value_id
                        WHERE pav.tenant_id = p.tenant_id
                          AND pav.product_id = p.id
                    ), '')
                ),
                'B'
            )
            || setweight(to_tsvector('simple', coalesce(p.description, '')), 'C')
            """;

    private static final String VARIANT_BOUND_OR_PRODUCT_IMAGE_SQL = """
                  AND (
                      pi.variant_id IS NULL
                      OR EXISTS (
                          SELECT 1 FROM public.product_variants pv_img
                          WHERE pv_img.tenant_id = pi.tenant_id
                            AND pv_img.product_id = pi.product_id
                            AND pv_img.id = pi.variant_id
                            AND pv_img.active = true
                            AND pv_img.currency = 'INR'
                            AND pv_img.weight_g > 0
                            AND pv_img.price_paise >= 0
                      )
                  )
            """;

    private static final String PUBLISHED_IMAGE_EXISTS_SQL = """
             EXISTS (
                SELECT 1 FROM public.product_images pi
                WHERE pi.tenant_id = p.tenant_id
                  AND pi.product_id = p.id
                  AND pi.status = 'PUBLISHED'
                  AND pi.active = true
                  AND pi.object_key IS NOT NULL
                  AND length(btrim(pi.alt_text)) > 0
            """ + VARIANT_BOUND_OR_PRODUCT_IMAGE_SQL + """
            )
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ProductSearchRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public enum PublicSortMode {
        NEWEST,
        RELEVANCE,
        PRICE_ASC,
        PRICE_DESC
    }

    public record AttributeFilterClause(UUID attributeId, List<UUID> valueIds) {}

    public record PublicProductSearchCriteria(
            String tsQueryExpression,
            List<UUID> visibleCategoryIds,
            UUID publishedCollectionId,
            List<AttributeFilterClause> descriptiveFilters,
            List<AttributeFilterClause> variantAxisFilters,
            Long minPricePaise,
            Long maxPricePaise,
            PublicSortMode sortMode,
            DecodedTypedCursor cursor,
            int limitPlusOne) {}

    public record PublicProductCardRow(
            UUID id,
            String slug,
            String title,
            String description,
            boolean codAllowed,
            long minPricePaise,
            long maxPricePaise,
            Long compareAtPaise,
            String currency,
            Instant publishedAt,
            long scaledRank) {}

    public record PublicSuggestionRow(
            UUID productId,
            String slug,
            String title,
            String matchedSku,
            String suggestionType,
            long minPricePaise,
            String currency) {}

    public record CollectionCardRow(PublicProductCardRow card, int position, UUID collectionProductId) {}

    public record PublicMediaRef(UUID id, UUID productId, UUID variantId, String objectKey, String contentType) {}

    public void refreshProductSearchVector(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("UPDATE public.products p SET search_vector = " + REFRESH_VECTOR_EXPR
                        + " WHERE p.tenant_id = :tenantId AND p.id = :productId")
                .param("tenantId", tenantId)
                .param("productId", productId)
                .update();
    }

    public void refreshSearchVectorsForCategory(UUID tenantId, UUID categoryId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("UPDATE public.products p SET search_vector = " + REFRESH_VECTOR_EXPR
                        + " WHERE p.tenant_id = :tenantId AND EXISTS ("
                        + "SELECT 1 FROM public.product_categories pc "
                        + "WHERE pc.tenant_id = p.tenant_id AND pc.product_id = p.id AND pc.category_id = :categoryId)")
                .param("tenantId", tenantId)
                .param("categoryId", categoryId)
                .update();
    }

    public void refreshSearchVectorsForAttribute(UUID tenantId, UUID attributeId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("UPDATE public.products p SET search_vector = " + REFRESH_VECTOR_EXPR
                        + " WHERE p.tenant_id = :tenantId AND EXISTS ("
                        + "SELECT 1 FROM public.product_attribute_values pav "
                        + "WHERE pav.tenant_id = p.tenant_id AND pav.product_id = p.id "
                        + "AND pav.attribute_id = :attributeId)")
                .param("tenantId", tenantId)
                .param("attributeId", attributeId)
                .update();
    }

    public List<PublicProductCardRow> searchPublicProducts(UUID tenantId, PublicProductSearchCriteria criteria) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (criteria.visibleCategoryIds() != null
                && criteria.visibleCategoryIds().isEmpty()) {
            return List.of();
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("tenantId", tenantId);
        params.put("limit", criteria.limitPlusOne());

        StringBuilder sql = new StringBuilder();
        appendVariantSummaryCte(sql, criteria, params);
        appendProductMatchCte(sql, criteria, params);
        appendSortAndCursorSelect(sql, criteria, params);

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query((rs, rowNum) -> mapCardRow(rs)).list();
    }

    public Optional<ProductStatus> findPublishedProductStatus(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT status FROM public.products WHERE tenant_id = :tenantId AND slug = :slug")
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query((rs, rowNum) -> ProductStatus.valueOf(rs.getString("status")))
                .optional();
    }

    public List<ProductImage> findPrimaryPublishedImages(UUID tenantId, List<UUID> productIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (productIds == null || productIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT DISTINCT ON (pi.product_id)
                               pi.id, pi.tenant_id, pi.product_id, pi.variant_id, pi.upload_id, pi.object_key,
                               pi.quarantine_key, pi.staged_key, pi.alt_text, pi.sort_order, pi.status, pi.active,
                               pi.expected_content_type, pi.expected_size_bytes, pi.upload_expires_at,
                               pi.upload_completed_at, pi.verified_content_type, pi.verified_size_bytes, pi.checksum,
                               pi.source_checksum, pi.derivative_width, pi.derivative_height,
                               pi.processing_attempt_id, pi.processing_lease_until, pi.rejection_reason,
                               pi.version, pi.created_at, pi.updated_at
                        FROM public.product_images pi
                        WHERE pi.tenant_id = :tenantId
                          AND pi.product_id IN (:productIds)
                          AND pi.status = 'PUBLISHED'
                          AND pi.active = true
                          AND pi.object_key IS NOT NULL
                          AND length(btrim(pi.alt_text)) > 0
                        """ + VARIANT_BOUND_OR_PRODUCT_IMAGE_SQL + """
                        ORDER BY pi.product_id, pi.sort_order ASC, pi.created_at ASC, pi.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("productIds", productIds)
                .query(this::mapImage)
                .list();
    }

    public List<ProductImage> findPublishedImagesByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT pi.id, pi.tenant_id, pi.product_id, pi.variant_id, pi.upload_id, pi.object_key,
                               pi.quarantine_key, pi.staged_key, pi.alt_text, pi.sort_order, pi.status, pi.active,
                               pi.expected_content_type, pi.expected_size_bytes, pi.upload_expires_at,
                               pi.upload_completed_at, pi.verified_content_type, pi.verified_size_bytes, pi.checksum,
                               pi.source_checksum, pi.derivative_width, pi.derivative_height,
                               pi.processing_attempt_id, pi.processing_lease_until, pi.rejection_reason,
                               pi.version, pi.created_at, pi.updated_at
                        FROM public.product_images pi
                        WHERE pi.tenant_id = :tenantId
                          AND pi.product_id = :productId
                          AND pi.status = 'PUBLISHED'
                          AND pi.active = true
                          AND pi.object_key IS NOT NULL
                          AND length(btrim(pi.alt_text)) > 0
                        """ + VARIANT_BOUND_OR_PRODUCT_IMAGE_SQL + """
                        ORDER BY pi.sort_order ASC, pi.created_at ASC, pi.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapImage)
                .list();
    }

    public Optional<PublicMediaRef> findPublicMediaDerivative(UUID tenantId, UUID mediaId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT pi.id, pi.product_id, pi.variant_id, pi.object_key, pi.verified_content_type
                        FROM public.product_images pi
                        JOIN public.products p
                          ON p.tenant_id = pi.tenant_id AND p.id = pi.product_id
                        WHERE pi.tenant_id = :tenantId
                          AND pi.id = :mediaId
                          AND pi.status = 'PUBLISHED'
                          AND pi.active = true
                          AND pi.object_key IS NOT NULL
                          AND length(btrim(pi.alt_text)) > 0
                          AND p.status = 'PUBLISHED'
                          AND EXISTS (
                              SELECT 1 FROM public.product_variants pv
                              WHERE pv.tenant_id = p.tenant_id
                                AND pv.product_id = p.id
                                AND pv.active = true
                                AND pv.price_paise >= 0
                                AND pv.currency = 'INR'
                                AND pv.weight_g > 0
                          )
                        """ + VARIANT_BOUND_OR_PRODUCT_IMAGE_SQL)
                .param("tenantId", tenantId)
                .param("mediaId", mediaId)
                .query((rs, rowNum) -> new PublicMediaRef(
                        rs.getObject("id", UUID.class),
                        rs.getObject("product_id", UUID.class),
                        rs.getObject("variant_id", UUID.class),
                        rs.getString("object_key"),
                        rs.getString("verified_content_type")))
                .optional();
    }

    public List<PublicSuggestionRow> suggestPublishedProducts(UUID tenantId, String normalizedQuery, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("SELECT set_config('pg_trgm.word_similarity_threshold', '0.35', true)")
                .query()
                .listOfRows();
        String lowerQuery = normalizedQuery.toLowerCase(Locale.ROOT);
        String escapedPrefix = escapeLikePrefix(lowerQuery) + "%";
        return jdbcClient
                .sql("""
                        WITH candidates AS (
                            SELECT p.id AS product_id,
                                   p.slug,
                                   p.title,
                                   NULL::text AS matched_sku,
                                   'PRODUCT' AS suggestion_type,
                                   CASE WHEN lower(p.title) LIKE :prefixPattern ESCAPE '\\' THEN 2.0 ELSE 0.0 END
                                       + GREATEST(
                                           similarity(lower(p.title), :lowerQuery),
                                           word_similarity(:lowerQuery, lower(p.title))) AS score,
                                   ev.min_price_paise
                            FROM public.products p
                            JOIN (
                                SELECT pv.product_id, MIN(pv.price_paise) AS min_price_paise
                                FROM public.product_variants pv
                                WHERE pv.tenant_id = :tenantId
                                  AND pv.active = true
                                  AND pv.currency = 'INR'
                                  AND pv.weight_g > 0
                                  AND pv.price_paise >= 0
                                GROUP BY pv.product_id
                            ) ev ON ev.product_id = p.id
                            WHERE p.tenant_id = :tenantId
                              AND p.status = 'PUBLISHED'
                              AND (lower(p.title) LIKE :prefixPattern ESCAPE '\\'
                                   OR lower(p.title) % :lowerQuery
                                   OR :lowerQuery <% lower(p.title))
                              AND
                        """ + PUBLISHED_IMAGE_EXISTS_SQL + """
                            UNION ALL
                            SELECT p.id AS product_id,
                                   p.slug,
                                   p.title,
                                   sku_hit.sku AS matched_sku,
                                   'SKU' AS suggestion_type,
                                   CASE WHEN lower(sku_hit.sku) LIKE :prefixPattern ESCAPE '\\' THEN 1.8 ELSE 0.0 END
                                       + similarity(lower(sku_hit.sku), :lowerQuery) AS score,
                                   ev.min_price_paise
                            FROM public.products p
                            JOIN LATERAL (
                                SELECT pv.sku
                                FROM public.product_variants pv
                                WHERE pv.tenant_id = p.tenant_id
                                  AND pv.product_id = p.id
                                  AND pv.active = true
                                  AND (lower(pv.sku) LIKE :prefixPattern ESCAPE '\\' OR lower(pv.sku) % :lowerQuery)
                                ORDER BY similarity(lower(pv.sku), :lowerQuery) DESC, pv.sku ASC
                                LIMIT 1
                            ) sku_hit ON true
                            JOIN (
                                SELECT pv.product_id, MIN(pv.price_paise) AS min_price_paise
                                FROM public.product_variants pv
                                WHERE pv.tenant_id = :tenantId
                                  AND pv.active = true
                                  AND pv.currency = 'INR'
                                  AND pv.weight_g > 0
                                  AND pv.price_paise >= 0
                                GROUP BY pv.product_id
                            ) ev ON ev.product_id = p.id
                            WHERE p.tenant_id = :tenantId
                              AND p.status = 'PUBLISHED'
                              AND
                        """ + PUBLISHED_IMAGE_EXISTS_SQL + """
                        ),
                        deduped AS (
                            SELECT DISTINCT ON (product_id)
                                   product_id, slug, title, matched_sku, suggestion_type, score, min_price_paise
                            FROM candidates
                            ORDER BY product_id, score DESC, suggestion_type ASC
                        )
                        SELECT product_id, slug, title, matched_sku, suggestion_type, min_price_paise, 'INR' AS currency
                        FROM deduped
                        ORDER BY score DESC, title ASC, product_id ASC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("lowerQuery", lowerQuery)
                .param("prefixPattern", escapedPrefix)
                .param("limit", limit)
                .query((rs, rowNum) -> new PublicSuggestionRow(
                        rs.getObject("product_id", UUID.class),
                        rs.getString("slug"),
                        rs.getString("title"),
                        rs.getString("matched_sku"),
                        rs.getString("suggestion_type"),
                        rs.getLong("min_price_paise"),
                        rs.getString("currency")))
                .list();
    }

    public List<CollectionCardRow> listPublishedCollectionProducts(
            UUID tenantId, UUID collectionId, Integer cursorPosition, UUID cursorLinkId, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT p.id, p.slug, p.title, p.description, p.cod_allowed, p.published_at,
                       ev.min_price_paise, ev.max_price_paise, ev.anchor_compare_at_paise,
                       cp.position, cp.id AS collection_product_id
                FROM public.collection_products cp
                JOIN public.products p
                  ON p.tenant_id = cp.tenant_id AND p.id = cp.product_id
                JOIN (
                    SELECT pv.product_id,
                           MIN(pv.price_paise) AS min_price_paise,
                           MAX(pv.price_paise) AS max_price_paise,
                           (ARRAY_AGG(pv.compare_at_paise ORDER BY pv.price_paise ASC, pv.id ASC))[1]
                               AS anchor_compare_at_paise
                    FROM public.product_variants pv
                    WHERE pv.tenant_id = :tenantId
                      AND pv.active = true
                      AND pv.currency = 'INR'
                      AND pv.weight_g > 0
                      AND pv.price_paise >= 0
                    GROUP BY pv.product_id
                ) ev ON ev.product_id = p.id
                WHERE cp.tenant_id = :tenantId
                  AND cp.collection_id = :collectionId
                  AND p.status = 'PUBLISHED'
                  AND
                """ + PUBLISHED_IMAGE_EXISTS_SQL);
        if (cursorPosition != null && cursorLinkId != null) {
            sql.append(" AND (cp.position > :cursorPos OR (cp.position = :cursorPos AND cp.id > :cursorLinkId))");
        }
        sql.append(" ORDER BY cp.position ASC, cp.id ASC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient
                .sql(sql.toString())
                .param("tenantId", tenantId)
                .param("collectionId", collectionId)
                .param("limit", limitPlusOne);
        if (cursorPosition != null && cursorLinkId != null) {
            spec = spec.param("cursorPos", cursorPosition).param("cursorLinkId", cursorLinkId);
        }
        return spec.query((rs, rowNum) -> {
                    PublicProductCardRow card = new PublicProductCardRow(
                            rs.getObject("id", UUID.class),
                            rs.getString("slug"),
                            rs.getString("title"),
                            rs.getString("description"),
                            rs.getBoolean("cod_allowed"),
                            rs.getLong("min_price_paise"),
                            rs.getLong("max_price_paise"),
                            rs.getObject("anchor_compare_at_paise", Long.class),
                            "INR",
                            rs.getObject("published_at", OffsetDateTime.class).toInstant(),
                            0L);
                    return new CollectionCardRow(
                            card, rs.getInt("position"), rs.getObject("collection_product_id", UUID.class));
                })
                .list();
    }

    private static void appendVariantSummaryCte(
            StringBuilder sql, PublicProductSearchCriteria criteria, Map<String, Object> params) {
        sql.append("""
                WITH eligible_variants AS (
                    SELECT pv.id, pv.product_id, pv.price_paise, pv.compare_at_paise
                    FROM public.product_variants pv
                    WHERE pv.tenant_id = :tenantId
                      AND pv.active = true
                      AND pv.currency = 'INR'
                      AND pv.weight_g > 0
                      AND pv.price_paise >= 0
                """);
        if (criteria.minPricePaise() != null) {
            sql.append(" AND pv.price_paise >= :minPricePaise");
            params.put("minPricePaise", criteria.minPricePaise());
        }
        if (criteria.maxPricePaise() != null) {
            sql.append(" AND pv.price_paise <= :maxPricePaise");
            params.put("maxPricePaise", criteria.maxPricePaise());
        }
        List<AttributeFilterClause> axisFilters = criteria.variantAxisFilters();
        for (int i = 0; i < axisFilters.size(); i++) {
            AttributeFilterClause clause = axisFilters.get(i);
            String attrKey = "axisAttr" + i;
            String valKey = "axisVals" + i;
            sql.append(
                            " AND EXISTS (SELECT 1 FROM public.variant_attribute_values vav WHERE vav.tenant_id = pv.tenant_id")
                    .append(" AND vav.variant_id = pv.id AND vav.attribute_id = :")
                    .append(attrKey)
                    .append(" AND vav.attribute_value_id IN (:")
                    .append(valKey)
                    .append("))");
            params.put(attrKey, clause.attributeId());
            params.put(valKey, clause.valueIds());
        }
        sql.append("""
                ),
                eligible_variant_summary AS (
                    SELECT ev.product_id,
                           MIN(ev.price_paise) AS min_price_paise,
                           MAX(ev.price_paise) AS max_price_paise,
                           (ARRAY_AGG(ev.compare_at_paise ORDER BY ev.price_paise ASC, ev.id ASC))[1]
                               AS anchor_compare_at_paise
                    FROM eligible_variants ev
                    GROUP BY ev.product_id
                ),
                """);
    }

    private static void appendProductMatchCte(
            StringBuilder sql, PublicProductSearchCriteria criteria, Map<String, Object> params) {
        String rankExpr = criteria.tsQueryExpression() != null
                ? "ROUND((ts_rank_cd(p.search_vector, to_tsquery('simple', :tsQuery)))::numeric * 1000000)::bigint"
                : "0::bigint";
        sql.append("""
                matched_products AS (
                    SELECT p.id, p.slug, p.title, p.description, p.cod_allowed, p.published_at,
                           FLOOR(EXTRACT(EPOCH FROM p.published_at))::bigint AS pub_epoch,
                           evs.min_price_paise, evs.max_price_paise, evs.anchor_compare_at_paise,
                """).append(rankExpr).append(" AS scaled_rank\n").append("""
                    FROM public.products p
                    JOIN eligible_variant_summary evs ON evs.product_id = p.id
                    WHERE p.tenant_id = :tenantId
                      AND p.status = 'PUBLISHED'
                      AND
                """).append(PUBLISHED_IMAGE_EXISTS_SQL);

        if (criteria.visibleCategoryIds() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM public.product_categories pc WHERE pc.tenant_id = p.tenant_id")
                    .append(" AND pc.product_id = p.id AND pc.category_id IN (:visibleCategoryIds))");
            params.put("visibleCategoryIds", criteria.visibleCategoryIds());
        }
        if (criteria.publishedCollectionId() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM public.collection_products cp WHERE cp.tenant_id = p.tenant_id")
                    .append(" AND cp.collection_id = :publishedCollectionId AND cp.product_id = p.id)");
            params.put("publishedCollectionId", criteria.publishedCollectionId());
        }
        List<AttributeFilterClause> descFilters = criteria.descriptiveFilters();
        for (int i = 0; i < descFilters.size(); i++) {
            AttributeFilterClause clause = descFilters.get(i);
            String attrKey = "descAttr" + i;
            String valKey = "descVals" + i;
            sql.append(
                            " AND EXISTS (SELECT 1 FROM public.product_attribute_values pav WHERE pav.tenant_id = p.tenant_id")
                    .append(" AND pav.product_id = p.id AND pav.attribute_id = :")
                    .append(attrKey)
                    .append(" AND pav.attribute_value_id IN (:")
                    .append(valKey)
                    .append("))");
            params.put(attrKey, clause.attributeId());
            params.put(valKey, clause.valueIds());
        }
        if (criteria.tsQueryExpression() != null) {
            sql.append(" AND p.search_vector @@ to_tsquery('simple', :tsQuery)");
            params.put("tsQuery", criteria.tsQueryExpression());
        }
        sql.append(")");
    }

    private static void appendSortAndCursorSelect(
            StringBuilder sql, PublicProductSearchCriteria criteria, Map<String, Object> params) {
        sql.append("""
                 SELECT id, slug, title, description, cod_allowed, published_at,
                        min_price_paise, max_price_paise, anchor_compare_at_paise, scaled_rank
                 FROM matched_products
                """);
        DecodedTypedCursor cursor = criteria.cursor();
        switch (criteria.sortMode()) {
            case NEWEST -> {
                if (cursor != null) {
                    sql.append(
                            " WHERE (published_at < :cursorPubAt OR (published_at = :cursorPubAt AND id < :cursorId))");
                    params.put(
                            "cursorPubAt",
                            OffsetDateTime.ofInstant(
                                    Instant.ofEpochSecond(cursor.primaryKey(), cursor.secondaryKey()), ZoneOffset.UTC));
                    params.put("cursorId", cursor.id());
                }
                sql.append(" ORDER BY published_at DESC, id DESC LIMIT :limit");
            }
            case PRICE_ASC -> {
                if (cursor != null) {
                    sql.append(
                            " WHERE (min_price_paise > :cursorPrice OR (min_price_paise = :cursorPrice AND id > :cursorId))");
                    params.put("cursorPrice", cursor.primaryKey());
                    params.put("cursorId", cursor.id());
                }
                sql.append(" ORDER BY min_price_paise ASC, id ASC LIMIT :limit");
            }
            case PRICE_DESC -> {
                if (cursor != null) {
                    sql.append(
                            " WHERE (min_price_paise < :cursorPrice OR (min_price_paise = :cursorPrice AND id < :cursorId))");
                    params.put("cursorPrice", cursor.primaryKey());
                    params.put("cursorId", cursor.id());
                }
                sql.append(" ORDER BY min_price_paise DESC, id DESC LIMIT :limit");
            }
            case RELEVANCE -> {
                if (cursor != null) {
                    sql.append(" WHERE (scaled_rank < :cursorRank")
                            .append(" OR (scaled_rank = :cursorRank AND pub_epoch < :cursorEpoch)")
                            .append(" OR (scaled_rank = :cursorRank AND pub_epoch = :cursorEpoch AND id < :cursorId))");
                    params.put("cursorRank", cursor.primaryKey());
                    params.put("cursorEpoch", cursor.secondaryKey());
                    params.put("cursorId", cursor.id());
                }
                sql.append(" ORDER BY scaled_rank DESC, pub_epoch DESC, id DESC LIMIT :limit");
            }
        }
    }

    private PublicProductCardRow mapCardRow(ResultSet rs) throws SQLException {
        return new PublicProductCardRow(
                rs.getObject("id", UUID.class),
                rs.getString("slug"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getBoolean("cod_allowed"),
                rs.getLong("min_price_paise"),
                rs.getLong("max_price_paise"),
                rs.getObject("anchor_compare_at_paise", Long.class),
                "INR",
                rs.getObject("published_at", OffsetDateTime.class).toInstant(),
                rs.getLong("scaled_rank"));
    }

    private ProductImage mapImage(ResultSet rs, int rowNum) throws SQLException {
        return new ProductImage(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getObject("variant_id", UUID.class),
                rs.getObject("upload_id", UUID.class),
                rs.getString("object_key"),
                rs.getString("quarantine_key"),
                rs.getString("staged_key"),
                rs.getString("alt_text"),
                rs.getInt("sort_order"),
                ProductImageStatus.valueOf(rs.getString("status")),
                rs.getBoolean("active"),
                rs.getString("expected_content_type"),
                rs.getLong("expected_size_bytes"),
                rs.getObject("upload_expires_at", OffsetDateTime.class).toInstant(),
                toInstant(rs.getObject("upload_completed_at", OffsetDateTime.class)),
                rs.getString("verified_content_type"),
                rs.getObject("verified_size_bytes", Long.class),
                rs.getString("checksum"),
                rs.getString("source_checksum"),
                rs.getObject("derivative_width", Integer.class),
                rs.getObject("derivative_height", Integer.class),
                rs.getObject("processing_attempt_id", UUID.class),
                toInstant(rs.getObject("processing_lease_until", OffsetDateTime.class)),
                rs.getString("rejection_reason"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private static String escapeLikePrefix(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
