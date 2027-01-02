package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.domain.ProductImageStatus;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for tenant-scoped {@code product_images} protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class ProductImageJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ProductImageJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insert(ProductImage image) {
        tenantTxExecutor.bindCurrentTransactionToTenant(image.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.product_images (
                            id, tenant_id, product_id, variant_id, upload_id, object_key, quarantine_key,
                            staged_key, alt_text, sort_order, status, active, expected_content_type,
                            expected_size_bytes, upload_expires_at, upload_completed_at, verified_content_type,
                            verified_size_bytes, checksum, source_checksum, derivative_width, derivative_height,
                            processing_attempt_id, processing_lease_until, rejection_reason,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :productId, :variantId, :uploadId, :objectKey, :quarantineKey,
                            :stagedKey, :altText, :sortOrder, :status, :active, :expectedContentType,
                            :expectedSizeBytes, :uploadExpiresAt, :uploadCompletedAt, :verifiedContentType,
                            :verifiedSizeBytes, :checksum, :sourceChecksum, :derivativeWidth, :derivativeHeight,
                            :processingAttemptId, :processingLeaseUntil, :rejectionReason,
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", image.id())
                .param("tenantId", image.tenantId())
                .param("productId", image.productId())
                .param("variantId", image.variantId())
                .param("uploadId", image.uploadId())
                .param("objectKey", image.objectKey())
                .param("quarantineKey", image.quarantineKey())
                .param("stagedKey", image.stagedKey())
                .param("altText", image.altText())
                .param("sortOrder", image.sortOrder())
                .param("status", image.status().name())
                .param("active", image.active())
                .param("expectedContentType", image.expectedContentType())
                .param("expectedSizeBytes", image.expectedSizeBytes())
                .param("uploadExpiresAt", toUtcOffset(image.uploadExpiresAt()))
                .param("uploadCompletedAt", toUtcOffset(image.uploadCompletedAt()))
                .param("verifiedContentType", image.verifiedContentType())
                .param("verifiedSizeBytes", image.verifiedSizeBytes())
                .param("checksum", image.checksum())
                .param("sourceChecksum", image.sourceChecksum())
                .param("derivativeWidth", image.derivativeWidth())
                .param("derivativeHeight", image.derivativeHeight())
                .param("processingAttemptId", image.processingAttemptId())
                .param("processingLeaseUntil", toUtcOffset(image.processingLeaseUntil()))
                .param("rejectionReason", image.rejectionReason())
                .param("version", image.version())
                .param("createdAt", toUtcOffset(image.createdAt()))
                .param("updatedAt", toUtcOffset(image.updatedAt()))
                .update();
    }

    public Optional<ProductImage> findById(UUID tenantId, UUID mediaId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, variant_id, upload_id, object_key, quarantine_key,
                               staged_key, alt_text, sort_order, status, active, expected_content_type,
                               expected_size_bytes, upload_expires_at, upload_completed_at, verified_content_type,
                               verified_size_bytes, checksum, source_checksum, derivative_width, derivative_height,
                               processing_attempt_id, processing_lease_until, rejection_reason,
                               version, created_at, updated_at
                        FROM public.product_images
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", mediaId)
                .query(this::mapImage)
                .optional();
    }

    public Optional<ProductImage> lockById(UUID tenantId, UUID mediaId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, variant_id, upload_id, object_key, quarantine_key,
                               staged_key, alt_text, sort_order, status, active, expected_content_type,
                               expected_size_bytes, upload_expires_at, upload_completed_at, verified_content_type,
                               verified_size_bytes, checksum, source_checksum, derivative_width, derivative_height,
                               processing_attempt_id, processing_lease_until, rejection_reason,
                               version, created_at, updated_at
                        FROM public.product_images
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", mediaId)
                .query(this::mapImage)
                .optional();
    }

    public List<ProductImage> listPublishedActiveByTenant(UUID tenantId, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int bounded = Math.max(1, Math.min(limit, 100));
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, variant_id, upload_id, object_key, quarantine_key,
                               staged_key, alt_text, sort_order, status, active, expected_content_type,
                               expected_size_bytes, upload_expires_at, upload_completed_at, verified_content_type,
                               verified_size_bytes, checksum, source_checksum, derivative_width, derivative_height,
                               processing_attempt_id, processing_lease_until, rejection_reason,
                               version, created_at, updated_at
                        FROM public.product_images
                        WHERE tenant_id = :tenantId
                          AND status = 'PUBLISHED'
                          AND active = true
                        ORDER BY updated_at DESC, id ASC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("limit", bounded)
                .query(this::mapImage)
                .list();
    }

    public List<ProductImage> listActiveGalleryByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, variant_id, upload_id, object_key, quarantine_key,
                               staged_key, alt_text, sort_order, status, active, expected_content_type,
                               expected_size_bytes, upload_expires_at, upload_completed_at, verified_content_type,
                               verified_size_bytes, checksum, source_checksum, derivative_width, derivative_height,
                               processing_attempt_id, processing_lease_until, rejection_reason,
                               version, created_at, updated_at
                        FROM public.product_images
                        WHERE tenant_id = :tenantId
                          AND product_id = :productId
                          AND active = true
                          AND status <> 'REJECTED'
                        ORDER BY sort_order ASC, created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapImage)
                .list();
    }

    public List<ProductImage> listByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, variant_id, upload_id, object_key, quarantine_key,
                               staged_key, alt_text, sort_order, status, active, expected_content_type,
                               expected_size_bytes, upload_expires_at, upload_completed_at, verified_content_type,
                               verified_size_bytes, checksum, source_checksum, derivative_width, derivative_height,
                               processing_attempt_id, processing_lease_until, rejection_reason,
                               version, created_at, updated_at
                        FROM public.product_images
                        WHERE tenant_id = :tenantId
                          AND product_id = :productId
                        ORDER BY sort_order ASC, created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapImage)
                .list();
    }

    public List<ProductImage> lockAllByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, variant_id, upload_id, object_key, quarantine_key,
                               staged_key, alt_text, sort_order, status, active, expected_content_type,
                               expected_size_bytes, upload_expires_at, upload_completed_at, verified_content_type,
                               verified_size_bytes, checksum, source_checksum, derivative_width, derivative_height,
                               processing_attempt_id, processing_lease_until, rejection_reason,
                               version, created_at, updated_at
                        FROM public.product_images
                        WHERE tenant_id = :tenantId AND product_id = :productId
                        ORDER BY id ASC
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapImage)
                .list();
    }

    public List<ProductImage> lockForShareByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, variant_id, upload_id, object_key, quarantine_key,
                               staged_key, alt_text, sort_order, status, active, expected_content_type,
                               expected_size_bytes, upload_expires_at, upload_completed_at, verified_content_type,
                               verified_size_bytes, checksum, source_checksum, derivative_width, derivative_height,
                               processing_attempt_id, processing_lease_until, rejection_reason,
                               version, created_at, updated_at
                        FROM public.product_images
                        WHERE tenant_id = :tenantId AND product_id = :productId
                        ORDER BY id ASC
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapImage)
                .list();
    }

    public int updateWithVersion(ProductImage updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.product_images
                        SET variant_id = :variantId,
                            object_key = :objectKey,
                            staged_key = :stagedKey,
                            alt_text = :altText,
                            sort_order = :sortOrder,
                            status = :status,
                            active = :active,
                            upload_completed_at = :uploadCompletedAt,
                            verified_content_type = :verifiedContentType,
                            verified_size_bytes = :verifiedSizeBytes,
                            checksum = :checksum,
                            source_checksum = :sourceChecksum,
                            derivative_width = :derivativeWidth,
                            derivative_height = :derivativeHeight,
                            processing_attempt_id = :processingAttemptId,
                            processing_lease_until = :processingLeaseUntil,
                            rejection_reason = :rejectionReason,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("variantId", updated.variantId())
                .param("objectKey", updated.objectKey())
                .param("stagedKey", updated.stagedKey())
                .param("altText", updated.altText())
                .param("sortOrder", updated.sortOrder())
                .param("status", updated.status().name())
                .param("active", updated.active())
                .param("uploadCompletedAt", toUtcOffset(updated.uploadCompletedAt()))
                .param("verifiedContentType", updated.verifiedContentType())
                .param("verifiedSizeBytes", updated.verifiedSizeBytes())
                .param("checksum", updated.checksum())
                .param("sourceChecksum", updated.sourceChecksum())
                .param("derivativeWidth", updated.derivativeWidth())
                .param("derivativeHeight", updated.derivativeHeight())
                .param("processingAttemptId", updated.processingAttemptId())
                .param("processingLeaseUntil", toUtcOffset(updated.processingLeaseUntil()))
                .param("rejectionReason", updated.rejectionReason())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("expectedVersion", expectedVersion)
                .update();
    }

    private ProductImage mapImage(ResultSet rs, int rowNum) throws SQLException {
        long verifiedLenRaw = rs.getLong("verified_size_bytes");
        Long verifiedLen = rs.wasNull() ? null : verifiedLenRaw;
        int widthRaw = rs.getInt("derivative_width");
        Integer width = rs.wasNull() ? null : widthRaw;
        int heightRaw = rs.getInt("derivative_height");
        Integer height = rs.wasNull() ? null : heightRaw;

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
                verifiedLen,
                rs.getString("checksum"),
                rs.getString("source_checksum"),
                width,
                height,
                rs.getObject("processing_attempt_id", UUID.class),
                toInstant(rs.getObject("processing_lease_until", OffsetDateTime.class)),
                rs.getString("rejection_reason"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    public int expireStaleUploadingRows(UUID tenantId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.product_images
                        SET status = 'REJECTED',
                            active = false,
                            rejection_reason = 'UPLOAD_EXPIRED',
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND status = 'UPLOADING'
                          AND upload_expires_at <= :now
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public long sumOccupiedStorageBytes(UUID tenantId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long total = jdbcClient
                .sql("""
                        SELECT COALESCE(SUM(COALESCE(verified_size_bytes, expected_size_bytes)), 0)
                        FROM public.product_images
                        WHERE tenant_id = :tenantId
                          AND active = true
                          AND (
                              status IN ('QUARANTINED', 'SCANNING', 'PUBLISHED')
                              OR (status = 'UPLOADING' AND upload_expires_at > :now)
                          )
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .query(Long.class)
                .single();
        return total == null ? 0L : total;
    }

    public long expireStaleUploadingAndSumOccupiedBytes(UUID tenantId, Instant now) {
        expireStaleUploadingRows(tenantId, now);
        return sumOccupiedStorageBytes(tenantId, now);
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
