package com.commerceos.shared.storage;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * Provider-neutral object storage boundary (ADR-013).
 */
public interface StoragePort {

    PresignedUrl createPresignedUpload(StoredObjectRef objectRef, String contentType, long maxBytes, Duration ttl);

    PresignedUploadAuthorization createPresignedPostUpload(
            StoredObjectRef objectRef, String contentType, long maxBytes, Duration ttl, Map<String, String> metadata);

    PresignedUrl createPresignedDownload(StoredObjectRef objectRef, Duration ttl);

    default PresignedUrl createPresignedDownload(
            StoredObjectRef objectRef, Duration ttl, String responseContentType, String responseContentDisposition) {
        return createPresignedDownload(objectRef, ttl);
    }

    Optional<StorageObjectMetadata> headObject(StoredObjectRef objectRef);

    byte[] readBoundedBytes(StoredObjectRef objectRef, long maxBytes);

    void putTrustedBytes(StoredObjectRef objectRef, String contentType, byte[] bytes);

    void copyObject(StoredObjectRef source, StoredObjectRef destination);

    void deleteObject(StoredObjectRef objectRef);

    record PresignedUrl(String url, Instant expiresAt) {}

    record PresignedUploadAuthorization(
            String method,
            String url,
            Map<String, String> formFields,
            Map<String, String> requiredHeaders,
            long maxBytes,
            Instant expiresAt) {}

    record StorageObjectMetadata(
            StoredObjectRef objectRef,
            long contentLength,
            String contentType,
            String etag,
            Map<String, String> metadata) {}

    final class StorageSizeExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public StorageSizeExceededException(String message) {
            super(message);
        }
    }

    final class StorageObjectNotFoundException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public StorageObjectNotFoundException(String message) {
            super(message);
        }
    }

    final class StorageUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public StorageUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
