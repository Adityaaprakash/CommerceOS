package com.commerceos.shared.error;

import java.io.Serializable;
import java.util.Objects;

/**
 * Safe RFC 9457 field validation violation using JSON Pointer references (API_STANDARDS.md).
 */
public record FieldViolation(String pointer, String message, String code) implements Serializable {

    public FieldViolation {
        Objects.requireNonNull(pointer, "pointer must not be null");
        Objects.requireNonNull(message, "message must not be null");
        code = code == null || code.isBlank() ? "INVALID_VALUE" : code;
    }
}
