package com.commerceos.shared.outbox;

/**
 * Consumer contract invoked outside database locks after outbox claim acquisition.
 * Implementations MUST enforce idempotency because delivery is at-least-once.
 */
public interface OutboxEventHandler {

    boolean supports(OutboxClaim claim);

    void handle(OutboxClaim claim);

    default String consumerGroup() {
        return "DEFAULT";
    }
}
