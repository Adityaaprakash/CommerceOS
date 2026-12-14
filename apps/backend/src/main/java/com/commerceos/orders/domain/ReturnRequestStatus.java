package com.commerceos.orders.domain;

/** Durable lifecycle for a post-delivery return; money movement remains a later-phase concern. */
public enum ReturnRequestStatus {
    REQUESTED,
    APPROVED,
    REJECTED,
    IN_TRANSIT,
    RECEIVED,
    INSPECTED,
    RESOLUTION_PENDING,
    WITHDRAWN,
    RESOLVED
}
