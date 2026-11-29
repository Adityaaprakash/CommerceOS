package com.commerceos.shared.storage;

import java.util.Objects;

public record StoredObjectRef(StorageBucketPurpose bucketPurpose, String objectKey) {

    public StoredObjectRef {
        Objects.requireNonNull(bucketPurpose, "bucketPurpose must not be null");
        if (objectKey == null || objectKey.isBlank()) {
            throw new IllegalArgumentException("objectKey must not be blank");
        }
    }
}
