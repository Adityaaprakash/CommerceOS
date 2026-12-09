package com.commerceos.fulfilment.domain;

/** Processing lifecycle states for durable {@code public.shipping_webhook_events}. */
public enum ShippingWebhookEventStatus {
    RECEIVED,
    PROCESSING,
    PROCESSED,
    FAILED,
    IGNORED
}
