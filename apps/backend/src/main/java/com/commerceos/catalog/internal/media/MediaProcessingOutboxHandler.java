package com.commerceos.catalog.internal.media;

import com.commerceos.catalog.application.MediaService;
import com.commerceos.catalog.application.MediaService.ClaimOutcome;
import com.commerceos.catalog.application.MediaService.ClaimResult;
import com.commerceos.catalog.domain.MediaInputPolicy;
import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.internal.media.SafeImageProcessor.SanitizedDerivative;
import com.commerceos.catalog.internal.media.SafeImageProcessor.UnsafeMediaException;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.storage.MalwareScannerPort;
import com.commerceos.shared.storage.MalwareScannerPort.ScanStatus;
import com.commerceos.shared.storage.MalwareScannerPort.ScanVerdict;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.StorageObjectNotFoundException;
import com.commerceos.shared.storage.StoragePort.StorageSizeExceededException;
import com.commerceos.shared.storage.StoragePort.StorageUnavailableException;
import com.commerceos.shared.storage.StoredObjectRef;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Tenant-scoped outbox consumer for {@code MEDIA_SCAN_REQUESTED} jobs.
 * Executes bounded download from immutable staging, real ClamAV INSTREAM scanning, and TwelveMonkeys
 * EXIF-stripping re-encoding outside DB locks, then atomically finalizes under attempt fencing.
 */
@Component
public class MediaProcessingOutboxHandler implements OutboxEventHandler {

    public static final String EVENT_TYPE_MEDIA_SCAN_REQUESTED = "MEDIA_SCAN_REQUESTED";
    private static final Logger log = LoggerFactory.getLogger(MediaProcessingOutboxHandler.class);
    private static final Duration PROCESSING_LEASE = Duration.ofMinutes(2);

    private final MediaService mediaService;
    private final StoragePort storagePort;
    private final MalwareScannerPort malwareScanner;
    private final SafeImageProcessor safeImageProcessor;

    public MediaProcessingOutboxHandler(
            MediaService mediaService,
            StoragePort storagePort,
            MalwareScannerPort malwareScanner,
            SafeImageProcessor safeImageProcessor) {
        this.mediaService = Objects.requireNonNull(mediaService, "mediaService must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.malwareScanner = Objects.requireNonNull(malwareScanner, "malwareScanner must not be null");
        this.safeImageProcessor = Objects.requireNonNull(safeImageProcessor, "safeImageProcessor must not be null");
    }

    @Override
    public boolean supports(OutboxClaim claim) {
        return EVENT_TYPE_MEDIA_SCAN_REQUESTED.equals(claim.eventType()) && claim.tenantId() != null;
    }

    @Override
    public void handle(OutboxClaim claim) {
        UUID tenantId = claim.tenantId();
        UUID mediaId = parseMediaId(claim.aggregateId());
        UUID attemptId = UUID.randomUUID();

        ClaimResult claimResult = mediaService.claimForProcessing(tenantId, mediaId, attemptId, PROCESSING_LEASE);
        if (claimResult.outcome() == ClaimOutcome.NOT_FOUND || claimResult.outcome() == ClaimOutcome.ALREADY_TERMINAL) {
            return;
        }
        if (claimResult.outcome() == ClaimOutcome.LEASED_ELSEWHERE) {
            throw new OutboxHandlingException(
                    "MEDIA_SCAN_LEASE_ACTIVE", "Media processing lease is currently held by another worker.", false);
        }

        ProductImage claimed = claimResult.image();
        if (claimed.stagedKey() == null || claimed.stagedKey().isBlank()) {
            mediaService.markContentRejected(
                    tenantId, mediaId, attemptId, "STAGED_KEY_MISSING", "No immutable staged upload key found.");
            return;
        }

        StoredObjectRef stagedRef = new StoredObjectRef(StorageBucketPurpose.QUARANTINE, claimed.stagedKey());
        StoredObjectRef quarantineRef = new StoredObjectRef(StorageBucketPurpose.QUARANTINE, claimed.quarantineKey());

        byte[] rawBytes = loadAndVerifyStagedBytes(tenantId, mediaId, attemptId, claimed, stagedRef);
        if (rawBytes == null) {
            return;
        }

        if (!scanWithClamAv(tenantId, mediaId, attemptId, rawBytes, stagedRef, quarantineRef)) {
            return;
        }

        SanitizedDerivative derivative =
                sanitizeImageBytes(tenantId, mediaId, attemptId, claimed, rawBytes, stagedRef, quarantineRef);
        if (derivative == null) {
            return;
        }

        publishDerivativeSafely(tenantId, mediaId, attemptId, claimed, derivative, stagedRef, quarantineRef);
    }

    private byte[] loadAndVerifyStagedBytes(
            UUID tenantId, UUID mediaId, UUID attemptId, ProductImage claimed, StoredObjectRef stagedRef) {
        byte[] rawBytes;
        try {
            rawBytes = storagePort.readBoundedBytes(stagedRef, MediaInputPolicy.MAX_UPLOAD_BYTES);
        } catch (StorageObjectNotFoundException ex) {
            mediaService.markContentRejected(
                    tenantId, mediaId, attemptId, "STAGED_OBJECT_MISSING", "Staged upload object was missing.");
            return null;
        } catch (StorageSizeExceededException ex) {
            mediaService.markContentRejected(
                    tenantId, mediaId, attemptId, "SIZE_LIMIT_EXCEEDED", "Staged upload exceeded safe byte ceiling.");
            tryDeleteQuietly(stagedRef);
            return null;
        } catch (StorageUnavailableException ex) {
            mediaService.releaseTransientAttempt(tenantId, mediaId, attemptId);
            throw new OutboxHandlingException(
                    "MEDIA_STORAGE_UNAVAILABLE", "Object storage unavailable while reading staged upload.", false);
        }

        if (rawBytes.length == 0) {
            mediaService.markContentRejected(
                    tenantId, mediaId, attemptId, "EMPTY_PAYLOAD", "Uploaded media payload is empty.");
            tryDeleteQuietly(stagedRef);
            return null;
        }
        if (claimed.sourceChecksum() != null
                && !SafeImageProcessor.sha256Hex(rawBytes).equals(claimed.sourceChecksum())) {
            mediaService.markContentRejected(
                    tenantId,
                    mediaId,
                    attemptId,
                    "SOURCE_CHECKSUM_MISMATCH",
                    "Staged upload integrity verification failed.");
            tryDeleteQuietly(stagedRef);
            return null;
        }
        return rawBytes;
    }

    private boolean scanWithClamAv(
            UUID tenantId,
            UUID mediaId,
            UUID attemptId,
            byte[] rawBytes,
            StoredObjectRef stagedRef,
            StoredObjectRef quarantineRef) {
        ScanVerdict verdict =
                malwareScanner.scan(new ByteArrayInputStream(rawBytes), MediaInputPolicy.MAX_UPLOAD_BYTES);
        if (verdict.status() == ScanStatus.CLEAN) {
            return true;
        }
        if (verdict.status() == ScanStatus.INFECTED) {
            mediaService.markContentRejected(
                    tenantId, mediaId, attemptId, "MALWARE_DETECTED", "Uploaded media rejected by malware scanner.");
            tryDeleteQuietly(stagedRef);
            tryDeleteQuietly(quarantineRef);
            return false;
        }
        if (verdict.status() == ScanStatus.SIZE_LIMIT_EXCEEDED) {
            mediaService.markContentRejected(
                    tenantId,
                    mediaId,
                    attemptId,
                    "SCAN_SIZE_LIMIT_EXCEEDED",
                    "Uploaded media exceeded scanner byte ceiling.");
            tryDeleteQuietly(stagedRef);
            tryDeleteQuietly(quarantineRef);
            return false;
        }
        log.warn(
                "Transient ClamAV scan failure mediaId={} status={} detail={}",
                mediaId,
                verdict.status(),
                verdict.safeDetail());
        mediaService.releaseTransientAttempt(tenantId, mediaId, attemptId);
        throw new OutboxHandlingException("MALWARE_SCANNER_" + verdict.status().name(), verdict.safeDetail(), false);
    }

    private SanitizedDerivative sanitizeImageBytes(
            UUID tenantId,
            UUID mediaId,
            UUID attemptId,
            ProductImage claimed,
            byte[] rawBytes,
            StoredObjectRef stagedRef,
            StoredObjectRef quarantineRef) {
        try {
            return safeImageProcessor.validateAndSanitize(rawBytes, claimed.expectedContentType());
        } catch (UnsafeMediaException ex) {
            mediaService.markContentRejected(tenantId, mediaId, attemptId, ex.reasonCode(), ex.getMessage());
            tryDeleteQuietly(stagedRef);
            tryDeleteQuietly(quarantineRef);
            return null;
        } catch (IllegalStateException ex) {
            log.warn("Media processor capacity temporarily busy mediaId={}", mediaId);
            mediaService.releaseTransientAttempt(tenantId, mediaId, attemptId);
            throw new OutboxHandlingException(
                    "MEDIA_PROCESSOR_BUSY", "Media processor capacity temporarily busy.", false);
        }
    }

    private void publishDerivativeSafely(
            UUID tenantId,
            UUID mediaId,
            UUID attemptId,
            ProductImage claimed,
            SanitizedDerivative derivative,
            StoredObjectRef stagedRef,
            StoredObjectRef quarantineRef) {
        String objectKey = MediaInputPolicy.derivativeKey(
                tenantId, claimed.productId(), mediaId, UUID.randomUUID(), derivative.fileExtension());
        StoredObjectRef mediaRef = new StoredObjectRef(StorageBucketPurpose.MEDIA, objectKey);

        try {
            storagePort.putTrustedBytes(mediaRef, derivative.contentType(), derivative.bytes());
        } catch (StorageUnavailableException ex) {
            mediaService.releaseTransientAttempt(tenantId, mediaId, attemptId);
            throw new OutboxHandlingException(
                    "MEDIA_STORAGE_WRITE_FAILED", "Object storage unavailable while writing safe derivative.", false);
        }

        boolean finalized;
        try {
            finalized = mediaService.finalizePublishedDerivative(tenantId, mediaId, attemptId, objectKey, derivative);
        } catch (RuntimeException ex) {
            tryDeleteQuietly(mediaRef);
            throw new OutboxHandlingException(
                    "MEDIA_FINALIZE_DB_ERROR", "Database error finalizing safe derivative.", false);
        }

        if (!finalized) {
            tryDeleteQuietly(mediaRef);
            return;
        }
        tryDeleteQuietly(stagedRef);
        tryDeleteQuietly(quarantineRef);
    }

    private static UUID parseMediaId(String aggregateId) {
        try {
            return UUID.fromString(aggregateId);
        } catch (IllegalArgumentException ex) {
            throw new OutboxHandlingException("INVALID_MEDIA_ID", "Invalid product image aggregate ID.", true);
        }
    }

    private void tryDeleteQuietly(StoredObjectRef ref) {
        try {
            storagePort.deleteObject(ref);
        } catch (RuntimeException ex) {
            log.warn("Best-effort cleanup failed for bucket={} key={}", ref.bucketPurpose(), ref.objectKey());
        }
    }
}
