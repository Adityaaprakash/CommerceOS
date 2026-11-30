package com.commerceos.shared.security;

/**
 * Server-enforced authentication lifecycle states for an active session.
 */
public enum AuthSessionState {
    AUTHENTICATED,
    MFA_ENROLL_REQUIRED,
    MFA_CHALLENGE
}
