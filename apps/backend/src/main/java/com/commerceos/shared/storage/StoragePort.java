package com.commerceos.shared.storage;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Provider-neutral object storage boundary (ADR-013).
 * Runtime S3/MinIO & ClamAV pipeline implementation belongs to Phases 3B/7A/7E.
 */
public interface StoragePort {

    PresignedUrl createPresignedUpload(
            StoredObjectRef objectRef, String contentType, long maxBytes, Duration ttl);

    PresignedUrl createPresignedDownload(StoredObjectRef objectRef, Duration ttl);

    Optional<StorageObjectMetadata> headObject(StoredObjectRef objectRef);

    void deleteObject(StoredObjectRef objectRef);

    record PresignedUrl(String url, Instant expiresAt) {}

    record StorageObjectMetadata(
            StoredObjectRef objectRef, long contentLength, String contentType, String etag) {}
}
