package com.commerceos.fulfilment.domain;

/**
 * External courier provider lifecycle action tracked with durable concurrency leases.
 */
public enum ShippingOperationType {
    CREATE_ORDER,
    ASSIGN_AWB,
    SCHEDULE_PICKUP,
    CANCEL_SHIPMENT
}
