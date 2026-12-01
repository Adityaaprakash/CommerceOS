package com.commerceos.catalog.domain;

/**
 * Approved product image quarantine, scanning, and verified-derivative lifecycle states.
 */
public enum ProductImageStatus {
    UPLOADING,
    QUARANTINED,
    SCANNING,
    PUBLISHED,
    REJECTED
}
