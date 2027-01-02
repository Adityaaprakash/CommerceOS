package com.commerceos.catalog.application;

import com.commerceos.catalog.application.MediaDtos.InitiateMediaUploadRequest;
import com.commerceos.catalog.application.MediaDtos.InitiateMediaUploadResponse;
import com.commerceos.catalog.application.MediaDtos.ProductImageListResponse;
import com.commerceos.catalog.application.MediaDtos.ProductImageResponse;
import com.commerceos.catalog.application.MediaDtos.UpdateProductImageRequest;
import com.commerceos.catalog.application.MediaDtos.UploadAuthorizationDto;
import com.commerceos.catalog.domain.CatalogInputPolicy;
import com.commerceos.catalog.domain.MediaInputPolicy;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.domain.ProductImageStatus;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.VariantInputPolicy;
import com.commerceos.catalog.internal.entitlement.CatalogEntitlementPolicy;
import com.commerceos.catalog.internal.media.SafeImageProcessor;
import com.commerceos.catalog.internal.media.SafeImageProcessor.SanitizedDerivative;
import com.commerceos.catalog.internal.persistence.ProductImageJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.PresignedUploadAuthorization;
import com.commerceos.shared.storage.StoragePort.StorageObjectMetadata;
import com.commerceos.shared.storage.StoragePort.StorageObjectNotFoundException;
import com.commerceos.shared.storage.StoragePort.StorageSizeExceededException;
import com.commerceos.shared.storage.StoragePort.StorageUnavailableException;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application service coordinating private quarantine uploads, immutable staging snapshots,
 * fenced async malware/sanitization worker transitions, gallery metadata updates, and
 * published-product media safety invariants.
 */
@Service
public class MediaService {

    private static final Logger log = LoggerFactory.getLogger(MediaService.class);
    private static final int MAX_REJECTION_REASON_LEN = 240;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final ProductJdbcRepository productRepository;
    private final ProductVariantJdbcRepository variantRepository;
    private final ProductImageJdbcRepository imageRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CatalogEntitlementPolicy entitlementPolicy;
    private final StoragePort storagePort;
    private final OutboxPublisher outboxPublisher;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public MediaService(
            MerchantAuthorizationGuard authorizationGuard,
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            ProductImageJdbcRepository imageRepository,
            TenantTransactionExecutor tenantTxExecutor,
            CatalogEntitlementPolicy entitlementPolicy,
            StoragePort storagePort,
            OutboxPublisher outboxPublisher,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.imageRepository = Objects.requireNonNull(imageRepository, "imageRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.entitlementPolicy = Objects.requireNonNull(entitlementPolicy, "entitlementPolicy must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public enum ClaimOutcome {
        CLAIMED,
        ALREADY_TERMINAL,
        NOT_FOUND,
        LEASED_ELSEWHERE
    }

    public record ClaimResult(ClaimOutcome outcome, ProductImage image) {

        public static ClaimResult claimed(ProductImage image) {
            return new ClaimResult(ClaimOutcome.CLAIMED, image);
        }

        public static ClaimResult alreadyTerminal(ProductImage image) {
            return new ClaimResult(ClaimOutcome.ALREADY_TERMINAL, image);
        }

        public static ClaimResult notFound() {
            return new ClaimResult(ClaimOutcome.NOT_FOUND, null);
        }

        public static ClaimResult leasedElsewhere() {
            return new ClaimResult(ClaimOutcome.LEASED_ELSEWHERE, null);
        }
    }

    private record ValidatedInitiateInput(
            UUID productId, UUID variantId, String contentType, long sizeBytes, String altText, int sortOrder) {}

    private record StagedUploadSnapshot(
            StoredObjectRef stagingRef, String stagingKey, long sizeBytes, String sha256Hex) {}

    public InitiateMediaUploadResponse initiateUpload(
            AuthenticatedActor actor, UUID tenantId, InitiateMediaUploadRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        ValidatedInitiateInput input = validateInitiateRequest(request);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            entitlementPolicy.reserveMediaUploadBytes(
                    tenantId,
                    tenant.status(),
                    input.sizeBytes(),
                    () -> imageRepository.expireStaleUploadingAndSumOccupiedBytes(tenantId, now));

            Product product = productRepository
                    .lockById(tenantId, input.productId())
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (product.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Media cannot be uploaded for an archived product.");
            }
            if (input.variantId() != null) {
                variantRepository
                        .lockForShareByProductAndId(tenantId, input.productId(), input.variantId())
                        .orElseThrow(() -> CommerceOsException.notFound(
                                "Referenced product variant was not found for this product."));
            }

            UUID mediaId = UUID.randomUUID();
            UUID uploadId = UUID.randomUUID();
            String quarantineKey = MediaInputPolicy.quarantineKey(tenantId, mediaId, uploadId);
            StoredObjectRef quarantineRef = new StoredObjectRef(StorageBucketPurpose.QUARANTINE, quarantineKey);
            Duration uploadTtl = Duration.ofMinutes(MediaInputPolicy.UPLOAD_TTL_MINUTES);
            PresignedUploadAuthorization auth = storagePort.createPresignedPostUpload(
                    quarantineRef,
                    input.contentType(),
                    input.sizeBytes(),
                    uploadTtl,
                    Map.of("tenant-id", tenantId.toString(), "media-id", mediaId.toString()));

            ProductImage pending = new ProductImage(
                    mediaId,
                    tenantId,
                    input.productId(),
                    input.variantId(),
                    uploadId,
                    null,
                    quarantineKey,
                    null,
                    input.altText(),
                    input.sortOrder(),
                    ProductImageStatus.UPLOADING,
                    true,
                    input.contentType(),
                    input.sizeBytes(),
                    now.plus(MediaInputPolicy.UPLOAD_TTL_MINUTES, ChronoUnit.MINUTES),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    1L,
                    now,
                    now);
            imageRepository.insert(pending);

            recordMerchantAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "MEDIA_UPLOAD_INITIATED",
                    mediaId,
                    Map.of(
                            "productId", input.productId().toString(),
                            "expectedContentType", input.contentType(),
                            "expectedSizeBytes", input.sizeBytes()),
                    now);

            return new InitiateMediaUploadResponse(
                    pending.id(),
                    pending.productId(),
                    pending.variantId(),
                    pending.status(),
                    pending.expectedContentType(),
                    pending.expectedSizeBytes(),
                    pending.altText(),
                    pending.sortOrder(),
                    new UploadAuthorizationDto(
                            auth.method(),
                            auth.url(),
                            auth.formFields(),
                            auth.requiredHeaders(),
                            auth.maxBytes(),
                            auth.expiresAt()),
                    pending.version(),
                    pending.createdAt());
        });
    }

    public ProductImageResponse completeUpload(
            AuthenticatedActor actor, UUID tenantId, UUID mediaId, long expectedVersion) {
        Objects.requireNonNull(mediaId, "mediaId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        ProductImage preflight = txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            ProductImage existing = imageRepository
                    .findById(tenantId, mediaId)
                    .orElseThrow(() -> CommerceOsException.notFound("Media upload was not found."));
            assertCompletableState(existing, expectedVersion, now);
            Product product = productRepository
                    .findById(tenantId, existing.productId())
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (product.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Cannot complete upload for an archived product.");
            }
            return existing;
        });

        StagedUploadSnapshot snapshot = snapshotQuarantineToStaging(preflight);
        StoredObjectRef quarantineRef = new StoredObjectRef(StorageBucketPurpose.QUARANTINE, preflight.quarantineKey());
        ProductImage updated;
        try {
            updated = txTemplate.execute(
                    status -> persistUploadCompletion(workspace, tenantId, mediaId, expectedVersion, snapshot, now));
        } catch (RuntimeException ex) {
            tryDeleteObject(snapshot.stagingRef());
            throw ex;
        }
        tryDeleteObject(quarantineRef);
        return toImageResponse(updated);
    }

    public ProductImageResponse getMediaUploadStatus(AuthenticatedActor actor, UUID tenantId, UUID mediaId) {
        Objects.requireNonNull(mediaId, "mediaId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        ProductImage image = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> imageRepository
                        .findById(tenantId, mediaId)
                        .orElseThrow(() -> CommerceOsException.notFound("Media item was not found.")));
        return toImageResponse(image);
    }

    public long reapExpiredUploadingMedia(UUID tenantId, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Instant effectiveNow = now != null ? now : clock.instant();
        return entitlementPolicy.reapExpiredMediaStorage(
                tenantId, () -> imageRepository.expireStaleUploadingAndSumOccupiedBytes(tenantId, effectiveNow));
    }

    public ProductImageListResponse listProductImages(AuthenticatedActor actor, UUID tenantId, UUID productId) {
        Objects.requireNonNull(productId, "productId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        List<ProductImage> images = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            productRepository
                    .findById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            return imageRepository.listByProductId(tenantId, productId);
        });
        return new ProductImageListResponse(
                images.stream().map(MediaService::toImageResponse).toList());
    }

    public ProductImageResponse updateProductImage(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID productId,
            UUID mediaId,
            long expectedVersion,
            UpdateProductImageRequest request) {
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(mediaId, "mediaId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        ProductImage updated = txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            entitlementPolicy.lockStorageCounterBeforeDomain(tenantId);

            Product product = productRepository
                    .lockById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (product.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Images on an archived product cannot be modified.");
            }

            // Lock referenced variant (FOR SHARE) before product_images (FOR UPDATE) to maintain canonical lock order.
            UUID resolvedVariantId = null;
            if (!Boolean.TRUE.equals(request.clearVariant()) && request.variantId() != null) {
                resolvedVariantId = request.variantId();
                variantRepository
                        .lockForShareByProductAndId(tenantId, productId, resolvedVariantId)
                        .orElseThrow(() -> CommerceOsException.notFound(
                                "Referenced product variant was not found for this product."));
            }

            List<ProductImage> lockedImages = imageRepository.lockAllByProductId(tenantId, productId);
            ProductImage existing = lockedImages.stream()
                    .filter(img -> img.id().equals(mediaId))
                    .findFirst()
                    .orElseThrow(() -> CommerceOsException.notFound("Product image was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Product image ETag version mismatch; reload and retry.");
            }
            if (existing.status() == ProductImageStatus.REJECTED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Rejected media items cannot be updated.");
            }

            List<String> changedFields = new ArrayList<>();
            ProductImage candidate = applyMetadataUpdates(existing, request, resolvedVariantId, now, changedFields);

            if (product.status() == ProductStatus.PUBLISHED) {
                assertPublishedProductRetainsApprovedImage(lockedImages, candidate);
            }

            int rows = imageRepository.updateWithVersion(candidate, expectedVersion);
            if (rows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent product image modification detected.");
            }
            if (existing.status() != ProductImageStatus.REJECTED && existing.active() != candidate.active()) {
                long occupiedBytes = existing.verifiedSizeBytes() != null
                        ? existing.verifiedSizeBytes()
                        : existing.expectedSizeBytes();
                long signedDelta = candidate.active() ? occupiedBytes : -occupiedBytes;
                entitlementPolicy.reconcileMediaStorageBytes(tenantId, signedDelta, signedDelta > 0L);
            }

            recordMerchantAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "PRODUCT_IMAGE_UPDATED",
                    mediaId,
                    Map.of(
                            "productId", productId.toString(),
                            "version", candidate.version(),
                            "active", candidate.active(),
                            "changedFields", String.join(",", changedFields)),
                    now);
            return candidate;
        });
        return toImageResponse(updated);
    }

    public ClaimResult claimForProcessing(UUID tenantId, UUID mediaId, UUID attemptId, Duration leaseDuration) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(mediaId, "mediaId must not be null");
        Objects.requireNonNull(attemptId, "attemptId must not be null");
        Objects.requireNonNull(leaseDuration, "leaseDuration must not be null");
        Instant now = clock.instant();

        return tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            Optional<ProductImage> found = imageRepository.lockById(tenantId, mediaId);
            if (found.isEmpty()) {
                return ClaimResult.notFound();
            }
            ProductImage existing = found.get();
            if (existing.status() == ProductImageStatus.PUBLISHED
                    || existing.status() == ProductImageStatus.REJECTED
                    || existing.status() == ProductImageStatus.UPLOADING) {
                return ClaimResult.alreadyTerminal(existing);
            }
            if (existing.status() == ProductImageStatus.SCANNING
                    && existing.processingLeaseUntil() != null
                    && existing.processingLeaseUntil().isAfter(now)) {
                return ClaimResult.leasedElsewhere();
            }

            ProductImage claimed = new ProductImage(
                    existing.id(),
                    existing.tenantId(),
                    existing.productId(),
                    existing.variantId(),
                    existing.uploadId(),
                    null,
                    existing.quarantineKey(),
                    existing.stagedKey(),
                    existing.altText(),
                    existing.sortOrder(),
                    ProductImageStatus.SCANNING,
                    existing.active(),
                    existing.expectedContentType(),
                    existing.expectedSizeBytes(),
                    existing.uploadExpiresAt(),
                    existing.uploadCompletedAt(),
                    null,
                    existing.verifiedSizeBytes(),
                    null,
                    existing.sourceChecksum(),
                    null,
                    null,
                    attemptId,
                    now.plus(leaseDuration),
                    null,
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);
            int rows = imageRepository.updateWithVersion(claimed, existing.version());
            if (rows != 1) {
                return ClaimResult.leasedElsewhere();
            }
            return ClaimResult.claimed(claimed);
        });
    }

    public boolean releaseTransientAttempt(UUID tenantId, UUID mediaId, UUID attemptId) {
        Instant now = clock.instant();
        return Boolean.TRUE.equals(tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            Optional<ProductImage> found = imageRepository.lockById(tenantId, mediaId);
            if (found.isEmpty()) {
                return false;
            }
            ProductImage existing = found.get();
            if (existing.status() != ProductImageStatus.SCANNING
                    || !Objects.equals(existing.processingAttemptId(), attemptId)) {
                return false;
            }
            ProductImage requeued = new ProductImage(
                    existing.id(),
                    existing.tenantId(),
                    existing.productId(),
                    existing.variantId(),
                    existing.uploadId(),
                    null,
                    existing.quarantineKey(),
                    existing.stagedKey(),
                    existing.altText(),
                    existing.sortOrder(),
                    ProductImageStatus.QUARANTINED,
                    existing.active(),
                    existing.expectedContentType(),
                    existing.expectedSizeBytes(),
                    existing.uploadExpiresAt(),
                    existing.uploadCompletedAt(),
                    null,
                    existing.verifiedSizeBytes(),
                    null,
                    existing.sourceChecksum(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);
            return imageRepository.updateWithVersion(requeued, existing.version()) == 1;
        }));
    }

    public boolean markContentRejected(
            UUID tenantId, UUID mediaId, UUID attemptId, String reasonCode, String safeMessage) {
        Instant now = clock.instant();
        String safeReason = truncateRejectionReason(reasonCode, safeMessage);
        return Boolean.TRUE.equals(tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            entitlementPolicy.lockStorageCounterBeforeDomain(tenantId);
            Optional<ProductImage> found = imageRepository.lockById(tenantId, mediaId);
            if (found.isEmpty()) {
                return false;
            }
            ProductImage existing = found.get();
            if (existing.status() != ProductImageStatus.SCANNING
                    || !Objects.equals(existing.processingAttemptId(), attemptId)) {
                return false;
            }
            ProductImage rejected = new ProductImage(
                    existing.id(),
                    existing.tenantId(),
                    existing.productId(),
                    existing.variantId(),
                    existing.uploadId(),
                    null,
                    existing.quarantineKey(),
                    null,
                    existing.altText(),
                    existing.sortOrder(),
                    ProductImageStatus.REJECTED,
                    false,
                    existing.expectedContentType(),
                    existing.expectedSizeBytes(),
                    existing.uploadExpiresAt(),
                    existing.uploadCompletedAt(),
                    null,
                    null,
                    null,
                    existing.sourceChecksum(),
                    null,
                    null,
                    null,
                    null,
                    safeReason,
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);
            int rows = imageRepository.updateWithVersion(rejected, existing.version());
            if (rows != 1) {
                return false;
            }
            if (existing.active()) {
                long occupiedBytes = existing.verifiedSizeBytes() != null
                        ? existing.verifiedSizeBytes()
                        : existing.expectedSizeBytes();
                entitlementPolicy.reconcileMediaStorageBytes(tenantId, -occupiedBytes, false);
            }
            recordSystemAudit(
                    tenantId,
                    "MEDIA_REJECTED",
                    mediaId,
                    AuditResult.FAILURE,
                    Map.of(
                            "productId",
                            existing.productId().toString(),
                            "reasonCode",
                            reasonCode == null ? "UNKNOWN" : reasonCode),
                    now);
            return true;
        }));
    }

    public boolean finalizePublishedDerivative(
            UUID tenantId, UUID mediaId, UUID attemptId, String objectKey, SanitizedDerivative derivative) {
        Instant now = clock.instant();
        return Boolean.TRUE.equals(tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            entitlementPolicy.lockStorageCounterBeforeDomain(tenantId);
            Optional<ProductImage> found = imageRepository.lockById(tenantId, mediaId);
            if (found.isEmpty()) {
                return false;
            }
            ProductImage existing = found.get();
            if (existing.status() != ProductImageStatus.SCANNING
                    || !Objects.equals(existing.processingAttemptId(), attemptId)) {
                return false;
            }
            ProductImage published = new ProductImage(
                    existing.id(),
                    existing.tenantId(),
                    existing.productId(),
                    existing.variantId(),
                    existing.uploadId(),
                    objectKey,
                    existing.quarantineKey(),
                    null,
                    existing.altText(),
                    existing.sortOrder(),
                    ProductImageStatus.PUBLISHED,
                    existing.active(),
                    existing.expectedContentType(),
                    existing.expectedSizeBytes(),
                    existing.uploadExpiresAt(),
                    existing.uploadCompletedAt(),
                    derivative.contentType(),
                    (long) derivative.bytes().length,
                    derivative.sha256Hex(),
                    existing.sourceChecksum(),
                    derivative.width(),
                    derivative.height(),
                    null,
                    null,
                    null,
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);
            int rows = imageRepository.updateWithVersion(published, existing.version());
            if (rows != 1) {
                return false;
            }
            if (existing.active()) {
                long previousBytes = existing.verifiedSizeBytes() != null
                        ? existing.verifiedSizeBytes()
                        : existing.expectedSizeBytes();
                long derivativeBytes = derivative.bytes().length;
                long deltaBytes = derivativeBytes - previousBytes;
                if (deltaBytes != 0L) {
                    entitlementPolicy.reconcileMediaStorageBytes(tenantId, deltaBytes, deltaBytes > 0L);
                }
            }
            recordSystemAudit(
                    tenantId,
                    "MEDIA_PUBLISHED",
                    mediaId,
                    AuditResult.SUCCESS,
                    Map.of(
                            "productId", existing.productId().toString(),
                            "contentType", derivative.contentType(),
                            "sizeBytes", derivative.bytes().length,
                            "width", derivative.width(),
                            "height", derivative.height(),
                            "checksum", derivative.sha256Hex()),
                    now);
            return true;
        }));
    }

    private ProductImage persistUploadCompletion(
            AuthorizedMerchantWorkspace workspace,
            UUID tenantId,
            UUID mediaId,
            long expectedVersion,
            StagedUploadSnapshot snapshot,
            Instant now) {
        authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
        entitlementPolicy.lockStorageCounterBeforeDomain(tenantId);

        ProductImage locked = imageRepository
                .lockById(tenantId, mediaId)
                .orElseThrow(() -> CommerceOsException.notFound("Media upload was not found."));
        assertCompletableState(locked, expectedVersion, now);
        Product product = productRepository
                .findById(tenantId, locked.productId())
                .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
        if (product.status() == ProductStatus.ARCHIVED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Cannot complete upload for an archived product.");
        }

        ProductImage queued = new ProductImage(
                locked.id(),
                locked.tenantId(),
                locked.productId(),
                locked.variantId(),
                locked.uploadId(),
                null,
                locked.quarantineKey(),
                snapshot.stagingKey(),
                locked.altText(),
                locked.sortOrder(),
                ProductImageStatus.QUARANTINED,
                locked.active(),
                locked.expectedContentType(),
                locked.expectedSizeBytes(),
                locked.uploadExpiresAt(),
                now,
                null,
                snapshot.sizeBytes(),
                null,
                snapshot.sha256Hex(),
                null,
                null,
                null,
                null,
                null,
                locked.version() + 1L,
                locked.createdAt(),
                now);
        int rows = imageRepository.updateWithVersion(queued, expectedVersion);
        if (rows != 1) {
            throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Concurrent media modification detected.");
        }
        if (locked.active()) {
            long previousBytes =
                    locked.verifiedSizeBytes() != null ? locked.verifiedSizeBytes() : locked.expectedSizeBytes();
            long deltaBytes = snapshot.sizeBytes() - previousBytes;
            if (deltaBytes != 0L) {
                entitlementPolicy.reconcileMediaStorageBytes(tenantId, deltaBytes, deltaBytes > 0L);
            }
        }

        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                null,
                "PRODUCT_IMAGE",
                mediaId.toString(),
                queued.version(),
                "MEDIA_SCAN_REQUESTED",
                1,
                Map.of(
                        "productId", queued.productId().toString(),
                        "mediaId", mediaId.toString(),
                        "expectedContentType", queued.expectedContentType(),
                        "sourceChecksum", snapshot.sha256Hex()),
                now,
                5));

        recordMerchantAudit(
                tenantId,
                workspace.merchantUserId(),
                "MEDIA_UPLOAD_COMPLETED",
                mediaId,
                Map.of(
                        "productId", queued.productId().toString(),
                        "verifiedSourceBytes", snapshot.sizeBytes(),
                        "sourceChecksum", snapshot.sha256Hex()),
                now);
        return queued;
    }

    private StagedUploadSnapshot snapshotQuarantineToStaging(ProductImage existing) {
        StoredObjectRef quarantineRef = new StoredObjectRef(StorageBucketPurpose.QUARANTINE, existing.quarantineKey());
        StorageObjectMetadata quarantineMeta;
        try {
            quarantineMeta = storagePort
                    .headObject(quarantineRef)
                    .orElseThrow(() -> CommerceOsException.validationFailed(
                            "Uploaded media object was not found in quarantine storage.",
                            List.of(new FieldViolation(
                                    "/mediaId",
                                    "Uploaded media object was not found in quarantine storage.",
                                    "QUARANTINE_OBJECT_MISSING"))));
        } catch (StorageUnavailableException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.MEDIA_STORAGE_UNAVAILABLE, "Media quarantine storage is temporarily unavailable.");
        }

        validateUploadedObjectMetadata(quarantineMeta, existing.expectedSizeBytes(), existing.expectedContentType());

        String stagingKey = MediaInputPolicy.stagingKey(existing.tenantId(), existing.id(), UUID.randomUUID());
        StoredObjectRef stagingRef = new StoredObjectRef(StorageBucketPurpose.QUARANTINE, stagingKey);
        try {
            storagePort.copyObject(quarantineRef, stagingRef);
            StorageObjectMetadata stagedMeta = storagePort
                    .headObject(stagingRef)
                    .orElseThrow(
                            () -> new StorageObjectNotFoundException("Staged snapshot missing immediately after copy"));
            validateUploadedObjectMetadata(stagedMeta, existing.expectedSizeBytes(), existing.expectedContentType());
            byte[] stagedBytes = storagePort.readBoundedBytes(stagingRef, existing.expectedSizeBytes());
            if (stagedBytes.length != stagedMeta.contentLength() || stagedBytes.length < 1) {
                throw CommerceOsException.validationFailed(
                        "Staged media object length did not match verified upload size.",
                        List.of(new FieldViolation(
                                "/sizeBytes", "Staged media object length mismatch.", "SIZE_MISMATCH")));
            }
            return new StagedUploadSnapshot(
                    stagingRef, stagingKey, stagedBytes.length, SafeImageProcessor.sha256Hex(stagedBytes));
        } catch (StorageObjectNotFoundException ex) {
            tryDeleteObject(stagingRef);
            throw CommerceOsException.validationFailed(
                    "Uploaded media object was removed before staging completed.",
                    List.of(new FieldViolation(
                            "/mediaId", "Uploaded object missing before staging.", "QUARANTINE_OBJECT_MISSING")));
        } catch (StorageSizeExceededException ex) {
            tryDeleteObject(stagingRef);
            throw CommerceOsException.validationFailed(
                    "Uploaded object exceeded the authorized byte limit.",
                    List.of(new FieldViolation(
                            "/sizeBytes", "Uploaded object exceeded authorized byte limit.", "SIZE_MISMATCH")));
        } catch (StorageUnavailableException ex) {
            tryDeleteObject(stagingRef);
            throw CommerceOsException.of(
                    ApiErrorCode.MEDIA_STORAGE_UNAVAILABLE, "Media storage is temporarily unavailable.");
        } catch (RuntimeException ex) {
            tryDeleteObject(stagingRef);
            throw ex;
        }
    }

    private static void validateUploadedObjectMetadata(
            StorageObjectMetadata meta, long expectedMaxBytes, String expectedContentType) {
        if (meta.contentLength() < 1L
                || meta.contentLength() > MediaInputPolicy.MAX_UPLOAD_BYTES
                || meta.contentLength() > expectedMaxBytes) {
            throw CommerceOsException.validationFailed(
                    "Uploaded media object size exceeds authorized quota.",
                    List.of(new FieldViolation(
                            "/sizeBytes",
                            "Uploaded media object size must be between 1 and " + expectedMaxBytes + " bytes.",
                            "SIZE_MISMATCH")));
        }
        String actualType = normalizeContentTypeOrNull(meta.contentType());
        if (actualType == null || !actualType.equals(expectedContentType)) {
            throw CommerceOsException.validationFailed(
                    "Uploaded media object Content-Type does not match authorized type.",
                    List.of(new FieldViolation(
                            "/contentType",
                            "Uploaded media Content-Type must match " + expectedContentType + ".",
                            "CONTENT_TYPE_MISMATCH")));
        }
    }

    private static void assertCompletableState(ProductImage existing, long expectedVersion, Instant now) {
        if (existing.version() != expectedVersion) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Media upload ETag version mismatch; reload and retry.");
        }
        if (existing.status() != ProductImageStatus.UPLOADING) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Upload completion is only allowed while status is UPLOADING; current status is "
                            + existing.status().name() + ".");
        }
        if (now.isAfter(existing.uploadExpiresAt())) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Presigned upload authorization has expired; initiate a new media upload.");
        }
    }

    private static ValidatedInitiateInput validateInitiateRequest(InitiateMediaUploadRequest request) {
        List<FieldViolation> violations = new ArrayList<>();
        if (request.productId() == null) {
            violations.add(new FieldViolation("/productId", "Product identifier is required.", "REQUIRED"));
        }
        String contentType =
                MediaInputPolicy.normalizeAllowedContentType(request.contentType(), "/contentType", violations);
        MediaInputPolicy.validateExpectedSize(request.sizeBytes(), "/sizeBytes", violations);
        String altText = CatalogInputPolicy.normalizeSingleLineText(
                request.altText(), "/altText", "Alt text", VariantInputPolicy.MAX_ALT_TEXT_LENGTH, true, violations);
        int sortOrder = request.sortOrder() == null ? 0 : request.sortOrder();
        if (sortOrder < 0) {
            violations.add(new FieldViolation("/sortOrder", "Sort order must be >= 0.", "INVALID_VALUE"));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Media upload request failed validation.", violations);
        }
        return new ValidatedInitiateInput(
                request.productId(), request.variantId(), contentType, request.sizeBytes(), altText, sortOrder);
    }

    private static ProductImage applyMetadataUpdates(
            ProductImage existing,
            UpdateProductImageRequest request,
            UUID resolvedVariantId,
            Instant now,
            List<String> changedFields) {
        List<FieldViolation> violations = new ArrayList<>();
        String altText = existing.altText();
        if (request.altText() != null) {
            altText = CatalogInputPolicy.normalizeSingleLineText(
                    request.altText(),
                    "/altText",
                    "Alt text",
                    VariantInputPolicy.MAX_ALT_TEXT_LENGTH,
                    true,
                    violations);
            if (!Objects.equals(altText, existing.altText())) {
                changedFields.add("altText");
            }
        }
        int sortOrder = request.sortOrder() == null ? existing.sortOrder() : request.sortOrder();
        if (sortOrder < 0) {
            violations.add(new FieldViolation("/sortOrder", "Sort order must be >= 0.", "INVALID_VALUE"));
        } else if (sortOrder != existing.sortOrder()) {
            changedFields.add("sortOrder");
        }
        UUID nextVariantId =
                resolveNextVariantId(existing.variantId(), resolvedVariantId, request.clearVariant(), changedFields);
        boolean active = request.active() == null ? existing.active() : request.active();
        if (active != existing.active()) {
            changedFields.add("active");
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Product image update validation failed.", violations);
        }
        return new ProductImage(
                existing.id(),
                existing.tenantId(),
                existing.productId(),
                nextVariantId,
                existing.uploadId(),
                existing.objectKey(),
                existing.quarantineKey(),
                existing.stagedKey(),
                altText,
                sortOrder,
                existing.status(),
                active,
                existing.expectedContentType(),
                existing.expectedSizeBytes(),
                existing.uploadExpiresAt(),
                existing.uploadCompletedAt(),
                existing.verifiedContentType(),
                existing.verifiedSizeBytes(),
                existing.checksum(),
                existing.sourceChecksum(),
                existing.derivativeWidth(),
                existing.derivativeHeight(),
                existing.processingAttemptId(),
                existing.processingLeaseUntil(),
                existing.rejectionReason(),
                existing.version() + 1L,
                existing.createdAt(),
                now);
    }

    private static UUID resolveNextVariantId(
            UUID currentVariantId, UUID requestedVariantId, Boolean clearVariant, List<String> changedFields) {
        UUID next = currentVariantId;
        if (Boolean.TRUE.equals(clearVariant)) {
            next = null;
        } else if (requestedVariantId != null) {
            next = requestedVariantId;
        }
        if (!Objects.equals(next, currentVariantId)) {
            changedFields.add("variantId");
        }
        return next;
    }

    private static void assertPublishedProductRetainsApprovedImage(
            List<ProductImage> lockedImages, ProductImage candidate) {
        boolean retainsApproved = lockedImages.stream()
                .map(img -> img.id().equals(candidate.id()) ? candidate : img)
                .anyMatch(ProductImage::isPublishedReady);
        if (!retainsApproved) {
            throw CommerceOsException.validationFailed(
                    "Published product cannot be left without an approved active image with alt text.",
                    List.of(new FieldViolation(
                            "/active",
                            "Published product must retain at least one approved active image with alt text.",
                            "APPROVED_IMAGE_ALT_TEXT_REQUIRED")));
        }
    }

    private static ProductImageResponse toImageResponse(ProductImage image) {
        return new ProductImageResponse(
                image.id(),
                image.productId(),
                image.variantId(),
                image.status(),
                image.active(),
                image.altText(),
                image.sortOrder(),
                image.expectedContentType(),
                image.expectedSizeBytes(),
                image.verifiedContentType(),
                image.verifiedSizeBytes(),
                image.checksum(),
                image.derivativeWidth(),
                image.derivativeHeight(),
                image.status() == ProductImageStatus.PUBLISHED ? image.objectKey() : null,
                image.rejectionReason(),
                image.version(),
                image.createdAt(),
                image.updatedAt());
    }

    private void tryDeleteObject(StoredObjectRef ref) {
        try {
            storagePort.deleteObject(ref);
        } catch (RuntimeException ex) {
            log.warn("Best-effort object cleanup failed for bucket={} key={}", ref.bucketPurpose(), ref.objectKey());
        }
    }

    private static String normalizeContentTypeOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        int semi = normalized.indexOf(';');
        return semi >= 0 ? normalized.substring(0, semi).trim() : normalized;
    }

    private static String truncateRejectionReason(String reasonCode, String safeMessage) {
        String code = reasonCode == null || reasonCode.isBlank() ? "REJECTED" : reasonCode.trim();
        String msg = safeMessage == null || safeMessage.isBlank()
                ? "Media failed security verification."
                : safeMessage.trim();
        String combined = code + ": " + msg;
        return combined.length() <= MAX_REJECTION_REASON_LEN
                ? combined
                : combined.substring(0, MAX_REJECTION_REASON_LEN);
    }

    private void recordMerchantAudit(
            UUID tenantId,
            UUID actorUserId,
            String action,
            UUID resourceId,
            Map<String, Object> metadata,
            Instant now) {
        Map<String, Object> safeMeta = new LinkedHashMap<>(metadata);
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "product_image:" + resourceId,
                AuditResult.SUCCESS,
                safeMeta,
                now,
                MDC.get("traceId")));
    }

    private void recordSystemAudit(
            UUID tenantId,
            String action,
            UUID resourceId,
            AuditResult result,
            Map<String, Object> metadata,
            Instant now) {
        Map<String, Object> safeMeta = new LinkedHashMap<>(metadata);
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                "media-worker",
                ActorType.SYSTEM,
                null,
                action,
                "product_image:" + resourceId,
                result,
                safeMeta,
                now,
                MDC.get("traceId")));
    }
}
