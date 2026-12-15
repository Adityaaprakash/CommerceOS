package com.commerceos.shared.outbox;

import java.io.Serial;
import java.time.Duration;
import java.util.Objects;

/**
 * Explicit failure thrown by an OutboxEventHandler to classify retryable vs terminal dead-letter failures
 * and optionally propagate a provider-requested {@code Retry-After} floor.
 */
public class OutboxHandlingException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String errorCode;
    private final boolean terminal;
    private final Duration retryAfter;

    public OutboxHandlingException(String errorCode, String safeSummary, boolean terminal) {
        this(errorCode, safeSummary, terminal, null);
    }

    public OutboxHandlingException(String errorCode, String safeSummary, boolean terminal, Duration retryAfter) {
        super(safeSummary);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.terminal = terminal;
        this.retryAfter = (retryAfter != null && !retryAfter.isNegative() && !retryAfter.isZero()) ? retryAfter : null;
    }

    public String errorCode() {
        return errorCode;
    }

    public boolean terminal() {
        return terminal;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
