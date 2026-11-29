package com.commerceos.shared.outbox;

import java.io.Serial;
import java.util.Objects;

/**
 * Explicit failure thrown by an OutboxEventHandler to classify retryable vs terminal dead-letter failures.
 */
public class OutboxHandlingException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String errorCode;
    private final boolean terminal;

    public OutboxHandlingException(String errorCode, String safeSummary, boolean terminal) {
        super(safeSummary);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.terminal = terminal;
    }

    public String errorCode() {
        return errorCode;
    }

    public boolean terminal() {
        return terminal;
    }
}
