package com.commerceos.shared.notification;

/**
 * Classifies outbound email provider failures so worker processing distinguishes
 * retryable transient failures, permanent configuration/validation failures, and
 * ambiguous timeouts where provider acceptance cannot be safely ruled out.
 */
public enum EmailFailureClassification {
    RETRYABLE,
    PERMANENT,
    AMBIGUOUS
}
